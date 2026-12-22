package io.hiki.app.comments

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.sharing.ShareTopBarButton
import io.hiki.app.theme.HikiTheme
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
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
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Roadmap bug "Comments Over UI": the margin's thread cards and count badges scroll with the page and must stay inside
 * the editor's viewport. Scrolled so a commented block passes under the top bar, the card (or badge) is clipped below
 * the bar and the bar's Share button still takes the click. The shell's structure: a Column of the top bar, then the
 * page (the editor draws after the bar, so anything it leaves unclipped covers the bar).
 */
@OptIn(ExperimentalTestApi::class)
class CommentsOverChromeUiTest {
    private val dataDirectory = File("build/test-tmp/comments-over-chrome-${System.nanoTime()}").apply { mkdirs() }
    // hiki/build (the test runs in hiki/app); a prefix names a set (before/after the fix).
    private val screenshotDirectory = File("../build/comments-over-ui-screenshots").apply { mkdirs() }
    private val screenshotPrefix = System.getenv("HIKI_SCREENSHOT_PREFIX") ?: "after"
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: SqliteHikiStore
    private val pageId = PageId.generate()
    private val anna = CommentAuthor("u-anna", "Anna Novak")
    private val longText = "The bus leaves at eight and the guide meets us at the station with the hand lenses. ".repeat(6).trim()

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(texts: List<String>): PageEditorState = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        var position: FractionalIndex? = null
        val blocks = texts.map { blockText ->
            val next = FractionalIndex.between(position, null)
            position = next
            Change.BlockCreate(io.hiki.core.model.BlockId.generate(), pageId, next, blockText)
        }
        store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Trip")) + blocks)
        val editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Trip" }, propertiesBackend = StorePageProperties(store))
        val editor = editing.open(pageId)
        withTimeout(5_000) { while (editor.blocks.size < texts.size) delay(5) }
        editor
    }

    private fun repositoryWithThreadOn(editor: PageEditorState, blockIndex: Int) = StubCommentsRepository(
        me = CommentAuthor("u-jan", "Jan"),
        rightsOf = { CommentRights(UserId("u-jan"), "Jan", canComment = true, canEdit = true, fullAccess = false) },
    ).apply {
        seed(
            listOf(
                StubCommentsRepository.stubThread(
                    ThreadId("thread-top"), pageId, CommentLevel.Block, ThreadPlacement.OnBlock(editor.blocks[blockIndex].id), anna, 1L,
                    listOf(Comment(CommentId("comment-top"), anna, "Should we add a rain plan? The trail gets slippery in June.", 1L)),
                ),
            ),
        )
    }

    /**
     * A 56 dp top bar with the Share button at [shareStart] (its bottom on the bar's bottom edge), then the editor.
     * Returns the page's comments and the count of Share clicks.
     */
    private fun ComposeUiTest.show(
        editor: PageEditorState,
        repository: StubCommentsRepository,
        listState: LazyListState,
        layout: CommentsGeometry,
        shareStart: Dp,
    ): Pair<() -> PageComments, () -> Int> {
        var shown: PageComments? = null
        var shareClicks = 0
        setContent {
            HikiTheme(darkTheme = false) {
                val scope = rememberCoroutineScope()
                val comments = remember {
                    PageComments(pageId, repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Trip" }).also { shown = it }
                }
                LaunchedEffect(comments) { comments.collect() }
                Column(Modifier.size(1_200.dp, 560.dp).background(MaterialTheme.colorScheme.surfaceContainerLowest)) {
                    Box(Modifier.fillMaxWidth().height(TopBarHeight).background(MaterialTheme.colorScheme.surfaceContainer).testTag("top-bar")) {
                        ShareTopBarButton(compact = false, onClick = { shareClicks++ }, modifier = Modifier.align(Alignment.BottomStart).offset(x = shareStart))
                    }
                    PageEditor(
                        editor = editor,
                        pageTitle = { null },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(start = layout.start, end = layout.end, top = 16.dp, bottom = 16.dp),
                        linkablePages = emptyList(),
                        storedTitle = "Trip",
                        modifier = Modifier.fillMaxWidth().weight(1f).testTag("editor-viewport"),
                        header = { Text("Header") },
                        listState = listState,
                        comments = comments,
                        commentsLayout = layout,
                    )
                }
            }
        }
        waitForIdle()
        return { shown!! } to { shareClicks }
    }

    /** Scrolls the list by [delta] pixels (positive: the content moves up). */
    private fun ComposeUiTest.scrollBy(listState: LazyListState, delta: Float) {
        runOnIdle { listState.dispatchRawDelta(delta) }
        waitForIdle()
    }

    private fun ComposeUiTest.saveScreenshot(name: String) {
        val image = onRoot().captureToImage().toAwtImage()
        ImageIO.write(image, "png", File(screenshotDirectory, "$screenshotPrefix-$name.png"))
    }

    private fun ComposeUiTest.viewport(): Rect = onNodeWithTag("editor-viewport").fetchSemanticsNode().boundsInRoot

    @Test
    fun aMarginCardScrolledUnderTheTopBarIsClippedAndShareStaysClickable() = runComposeUiTest {
        val editor = openEditor(listOf("Paragraph 1", longText) + (3..30).map { "Paragraph $it" })
        val listState = LazyListState()
        // The default show layout of CommentsEditorUiTest: the lane starts at 40 + 720 + 40 = 800 dp.
        val (comments, shareClicks) = show(editor, repositoryWithThreadOn(editor, 1), listState, CommentsGeometry(40.dp, 400.dp, 720.dp, CommentsLane.Cards), shareStart = 840.dp)
        waitUntil(timeoutMillis = 5_000) { comments().loaded }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("thread-card-thread-top")).fetchSemanticsNodes().isNotEmpty() }
        // The long block's first line 60 dp above the editor's top: still composed, its card's top under the bar.
        val textTop = onNodeWithText(longText).fetchSemanticsNode().boundsInRoot.top
        scrollBy(listState, textTop - (viewport().top - with(density) { 60.dp.toPx() }))
        assertTrue(onAllNodes(hasTestTag("thread-card-thread-top")).fetchSemanticsNodes().isNotEmpty(), "the card should still be shown")
        saveScreenshot("cards-scrolled-under-top-bar")

        val card = onNodeWithTag("thread-card-thread-top").fetchSemanticsNode().boundsInRoot
        val viewport = viewport()
        val share = onNodeWithTag("share-button").fetchSemanticsNode().boundsInRoot
        assertTrue(card.top >= viewport.top - 0.5f, "card $card draws above the editor's viewport $viewport")
        assertTrue(!card.overlaps(share), "card $card overlaps Share $share")
        onNodeWithTag("share-button").performClick()
        waitForIdle()
        assertEquals(1, shareClicks(), "the Share button should take the click")
        assertNull(comments().activeThreadId, "the click reached the card")
    }

    @Test
    fun aCountBadgeScrolledUnderTheTopBarIsClippedAndShareStaysClickable() = runComposeUiTest {
        val editor = openEditor((1..30).map { "Paragraph $it" })
        val listState = LazyListState()
        // Icons only: badges at 40 + 720 + 4 = 764 dp; Share starts at 750 dp, so a badge under the bar would cover it.
        val (comments, shareClicks) = show(editor, repositoryWithThreadOn(editor, 2), listState, CommentsGeometry(40.dp, 400.dp, 720.dp, CommentsLane.Badges), shareStart = 750.dp)
        waitUntil(timeoutMillis = 5_000) { comments().loaded }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("comment-badge")).fetchSemanticsNodes().isNotEmpty() }
        // The block's line centre 8 dp above the editor's top: the 32 dp badge reaches 24 dp into the bar.
        val lineCentre = onNodeWithText("Paragraph 3").fetchSemanticsNode().boundsInRoot.center.y
        scrollBy(listState, lineCentre - (viewport().top - with(density) { 8.dp.toPx() }))
        assertTrue(onAllNodes(hasTestTag("comment-badge")).fetchSemanticsNodes().isNotEmpty(), "the badge should still be shown")
        saveScreenshot("badges-scrolled-under-top-bar")

        val badge = onNodeWithTag("comment-badge").fetchSemanticsNode().boundsInRoot
        val viewport = viewport()
        assertTrue(badge.top >= viewport.top - 0.5f, "badge $badge draws above the editor's viewport $viewport")
        onNodeWithTag("share-button").performClick()
        waitForIdle()
        assertEquals(1, shareClicks(), "the Share button should take the click")
        assertNull(comments().popoverBlock, "the click reached the badge")
    }

    private companion object {
        val TopBarHeight = 56.dp
    }
}
