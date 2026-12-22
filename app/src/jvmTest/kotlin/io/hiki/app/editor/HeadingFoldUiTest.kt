package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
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
import kotlin.test.assertFalse
import kotlin.test.assertNull

/**
 * The heading fold chevron (docs/editor.md §16), and a mouse drag in the page header (title, page discussion) that
 * must stay there instead of selecting the first blocks (docs/editor.md §4).
 */
@OptIn(ExperimentalTestApi::class)
class HeadingFoldUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-heading-fold-ui-test").toFile()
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
                    header = { Text("Header line of the page") },
                )
            }
        }
        waitForIdle()
    }

    @Test
    fun aDragInThePageHeaderSelectsNoBlocks() = runComposeUiTest {
        val editor = openEditor("First block text", "Second block text")
        showEditor(editor)
        onNodeWithText("Header line of the page").performMouseInput {
            moveTo(centerLeft)
            press()
            moveTo(center)
            moveTo(centerRight)
            release()
        }
        waitForIdle()
        assertNull(editor.activeBlockId, "the press in the header placed no caret in a block")
        assertFalse(editor.hasSelection, "and selected nothing in the document")
    }

    @Test
    fun theChevronFoldsAndUnfoldsTheSection() = runComposeUiTest {
        val editor = openEditor("## Section", "Hidden body", "## Next", "Shown body")
        showEditor(editor)
        // Not hovered and expanded: the chevron is invisible and not a clickable node.
        onAllNodesWithTag(HEADING_CHEVRON_TAG).assertCountEquals(0)
        editor.toggleHeadingFold(editor.blocks[0].id)
        waitForIdle()
        onNodeWithText("Hidden body").assertDoesNotExist()
        onNodeWithText("Shown body").assertExists()
        assertEquals("## Section", editor.blocks[0].text, "folding writes nothing")
        // Collapsed, the chevron (left of ⋮) shows without hover and unfolds.
        onAllNodesWithTag(HEADING_CHEVRON_TAG).assertCountEquals(1)
        onAllNodesWithTag(HEADING_CHEVRON_TAG)[0].performClick()
        waitForIdle()
        onNodeWithText("Hidden body").assertExists()
    }

    @Test
    fun imagesAndTablesFoldWithTheSection() = runComposeUiTest {
        val editor = openEditor("## Section", "![A picture](b.png)", "| Cell head |\n| --- |\n| Cell body |", "## Next", "Shown body")
        showEditor(editor)
        val imageTag = "${io.hiki.app.images.IMAGE_BLOCK_TAG}-${editor.blocks[1].id.value}"
        onAllNodesWithTag(imageTag).assertCountEquals(1)
        onAllNodesWithText("Cell head", substring = true).assertCountEquals(1)
        editor.toggleHeadingFold(editor.blocks[0].id)
        waitForIdle()
        onAllNodesWithTag(imageTag).assertCountEquals(0)
        onAllNodesWithText("Cell head", substring = true).assertCountEquals(0)
        onNodeWithText("Shown body").assertExists()
    }
}
