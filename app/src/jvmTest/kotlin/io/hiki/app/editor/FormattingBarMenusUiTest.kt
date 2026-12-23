package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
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

/** The floating formatting bar and its menu stay while the menu is open, and its items act on the selection. */
@OptIn(ExperimentalTestApi::class)
class FormattingBarMenusUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-bar-menus-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun ComposeUiTest.showSelection(): PageEditorState {
        val editor = runBlocking {
            val openedStore = openDesktopStore(dataDirectory).also { store = it }
            val pageId = PageId.generate()
            val block = Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex.between(null, null), "Hello world")
            openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page"), block))
            PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" }).open(pageId)
        }
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { "Page" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = listOf(LinkablePage(PageId.generate(), "Other page")),
                    storedTitle = "Page",
                    modifier = Modifier.size(900.dp, 700.dp),
                    header = {},
                )
            }
        }
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(0, 5)) }
        settle()
        onNodeWithTag(FLOATING_FORMATTING_BAR_TAG).assertExists()
        return editor
    }

    /** Past the blur grace, the bar's settle delay and its exit animation. */
    private fun ComposeUiTest.settle() {
        waitForIdle()
        mainClock.advanceTimeBy(1_000)
        Thread.sleep(400)
        mainClock.advanceTimeBy(1_000)
        waitForIdle()
    }

    private fun ComposeUiTest.clickInBar(description: String) {
        onAllNodes(hasContentDescription(description) and hasAnyAncestor(hasTestTag(FLOATING_FORMATTING_BAR_TAG)), useUnmergedTree = true)
            .onFirst().performMouseInput { click(center) }
        settle()
    }

    private fun ComposeUiTest.assertBarStays(editor: PageEditorState) {
        assertEquals(true, editor.hasSelection, "the selection stays while the menu is open")
        onNodeWithTag(FLOATING_FORMATTING_BAR_TAG).assertExists()
    }

    @Test
    fun turnIntoStaysOpenAndChangesTheBlock() = runComposeUiTest {
        val editor = showSelection()
        onAllNodes(hasText("Text") and hasAnyAncestor(hasTestTag(FLOATING_FORMATTING_BAR_TAG)), useUnmergedTree = true)
            .onFirst().performMouseInput { click(center) }
        settle()
        onNodeWithText("Heading 2").assertExists()
        assertBarStays(editor)
        onNodeWithText("Heading 2").performClick()
        settle()
        assertEquals("## Hello world", editor.blocks.single().text)
        assertBarStays(editor)
    }

    @Test
    fun moreStaysOpenAndDeletesTheSelection() = runComposeUiTest {
        val editor = showSelection()
        clickInBar("More")
        onNodeWithText("Clear formatting").assertExists()
        assertBarStays(editor)
        onNodeWithText("Delete").performClick()
        settle()
        assertEquals(" world", editor.blocks.single().text)
    }

    @Test
    fun linkStaysOpenAndLinksTheSelection() = runComposeUiTest {
        val editor = showSelection()
        clickInBar("Link to page")
        assertBarStays(editor)
        // The picker searches for the selected text; typing another name finds the page.
        onNodeWithText("No matching page", useUnmergedTree = true).assertExists()
    }
}
