package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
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
 * A double-click on a block that is not being edited selects the word under the pointer as the block looked before
 * the first click (docs/editor.md §4), although that click revealed the Markdown marks and moved the text; the same for
 * a touch double-tap.
 */
@OptIn(ExperimentalTestApi::class)
class DoubleClickUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-double-click-test").toFile()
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
        waitForIdle()
    }

    /** The point in the middle of "more" (display offsets 13–17) in the formatted layout. */
    private fun SemanticsNodeInteraction.middleOfMore(): Offset {
        val layouts = mutableListOf<TextLayoutResult>()
        fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        val box = layouts.first().getBoundingBox(14)
        return Offset(box.right, box.center.y)
    }

    @Test
    fun doubleClickOnAnInactiveBlockSelectsTheWordThatWasUnderThePointer() = runComposeUiTest {
        val editor = openEditor("say **bold** and *more* now")
        showEditor(editor)
        val text = onNodeWithText("say bold and more now")
        val position = text.middleOfMore()
        text.performMouseInput { doubleClick(position) }
        waitForIdle()
        assertEquals(editor.blocks.single().id, editor.activeBlockId)
        // Raw "say **bold** and *more* now": "more" is [18, 22).
        assertEquals(TextRange(18, 22), editor.blockField.selection)
    }

    @Test
    fun doubleTapOnAnInactiveBlockSelectsTheWordThatWasUnderTheFinger() = runComposeUiTest {
        val editor = openEditor("say **bold** and *more* now")
        showEditor(editor)
        val text = onNodeWithText("say bold and more now")
        val position = text.middleOfMore()
        text.performTouchInput { doubleClick(position) }
        waitForIdle()
        assertEquals(editor.blocks.single().id, editor.activeBlockId)
        assertEquals(TextRange(18, 22), editor.blockField.selection)
    }

    @Test
    fun singleTapOnAnInactiveBlockPlacesTheCaret() = runComposeUiTest {
        val editor = openEditor("say **bold** and *more* now")
        showEditor(editor)
        val text = onNodeWithText("say bold and more now")
        val position = text.middleOfMore()
        text.performTouchInput { click(position) }
        waitForIdle()
        assertEquals(editor.blocks.single().id, editor.activeBlockId)
        // Inside the raw "more" [18, 22), collapsed: an ordinary caret, no word selection.
        val selection = editor.blockField.selection
        assertTrue(selection.collapsed && selection.start in 18..22, "caret at $selection")
    }
}
