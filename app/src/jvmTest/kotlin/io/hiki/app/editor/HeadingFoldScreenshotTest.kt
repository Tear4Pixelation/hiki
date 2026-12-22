package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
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
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test

/** Review PNGs of the heading fold chevron left of ⋮ (docs/editor.md §16): a collapsed heading, and a hovered open one. */
@OptIn(ExperimentalTestApi::class)
class HeadingFoldScreenshotTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-heading-fold-shot").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null
    private val outputDirectory = File("build/editor-screenshots").apply { mkdirs() }

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    @Test
    fun collapsedAndHovered() = runComposeUiTest {
        val editor = runBlocking {
            val openedStore = openDesktopStore(dataDirectory).also { store = it }
            val pageId = PageId.generate()
            val texts = listOf("# Page heading", "## Open heading", "Body text under the open heading.", "## Collapsed heading", "Folded away", "### Third level, inside", "More text.", "# Next part", "Text.")
            val positions = FractionalIndex.nBetween(null, null, texts.size)
            val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
            openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates)
            PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" }).open(pageId)
        }
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { "Page" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(start = 40.dp, end = 40.dp, top = 16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Page",
                    modifier = Modifier.size(640.dp, 420.dp),
                    header = { Text("Breadcrumbs") },
                )
            }
        }
        waitForIdle()
        runOnIdle { editor.toggleHeadingFold(editor.blocks[3].id) }
        mainClock.advanceTimeBy(3000)
        waitForIdle()
        onAllNodesWithText("Open heading").onFirst().performMouseInput { moveTo(center) }
        mainClock.advanceTimeBy(500)
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(outputDirectory, "heading-fold.png"))
    }
}
