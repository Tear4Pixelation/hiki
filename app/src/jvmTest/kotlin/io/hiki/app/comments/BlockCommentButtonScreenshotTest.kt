package io.hiki.app.comments

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.theme.HikiTheme
import io.hiki.core.access.UserId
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
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Review screenshot of the hover 💬 on a page without threads, at an iPad-like width where the centred column and the
 * comments geometry disagree (the roadmap bug): build/comment-button-screenshots/block-comment-button.png.
 */
@OptIn(ExperimentalTestApi::class)
class BlockCommentButtonScreenshotTest {
    private val outputDirectory = File("build/comment-button-screenshots").apply { mkdirs() }

    @Test
    fun hoveredBlockOnAPageWithoutThreads() = runComposeUiTest {
        val dataDirectory = File("build/test-tmp/comment-button-shot-${System.nanoTime()}").apply { mkdirs() }
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val pageId = PageId.generate()
        val longText = "Paragraph one, long enough to fill the column: " + "the bus leaves at eight and the guide meets us at the station.".repeat(3)
        val store = runBlocking { openDesktopStore(dataDirectory) as SqliteHikiStore }
        try {
            val editor = runBlocking {
                var position: FractionalIndex? = null
                val blocks = listOf(longText, "Paragraph two").map { blockText ->
                    val next = FractionalIndex.between(position, null)
                    position = next
                    Change.BlockCreate(BlockId.generate(), pageId, next, blockText)
                }
                store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Trip")) + blocks)
                val editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Trip" }, propertiesBackend = StorePageProperties(store))
                val opened = editing.open(pageId)
                withTimeout(5_000) { while (opened.blocks.size < 2) delay(5) }
                opened
            }
            val repository = StubCommentsRepository(
                me = CommentAuthor("u-jan", "Jan"),
                rightsOf = { CommentRights(UserId("u-jan"), "Jan", canComment = true, canEdit = true, fullAccess = false) },
            )
            setContent {
                HikiTheme(darkTheme = false) {
                    val scope = rememberCoroutineScope()
                    val comments = remember { PageComments(pageId, repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Trip" }) }
                    LaunchedEffect(comments) { comments.collect() }
                    PageEditor(
                        editor = editor,
                        pageTitle = { null },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(start = 200.dp, end = 104.dp, top = 16.dp, bottom = 16.dp),
                        linkablePages = emptyList(),
                        storedTitle = "Trip",
                        modifier = Modifier.size(1_024.dp, 400.dp),
                        header = { Text("Header") },
                        listState = remember { LazyListState() },
                        comments = comments,
                        commentsLayout = CommentsGeometry(60.dp, 244.dp, 720.dp, CommentsLane.Cards),
                    )
                }
            }
            waitForIdle()
            onNodeWithText(longText).performMouseInput { moveTo(center) }
            runCatching { waitUntil(timeoutMillis = 3_000) { onAllNodes(hasTestTag("block-comment-button")).fetchSemanticsNodes().isNotEmpty() } }
            waitForIdle()
            val file = File(outputDirectory, "block-comment-button.png")
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
            assertTrue(file.length() > 0)
        } finally {
            sessionScope.cancel()
            runBlocking { runCatching { store.close() } }
            dataDirectory.deleteRecursively()
        }
    }
}
