package io.hiki.app.comments

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.StorePageProperties
import io.hiki.storage.openDesktopStore
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.inbox.InboxPageTargets
import io.hiki.app.inbox.PageTargetRequest
import io.hiki.app.theme.HikiTheme
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.notifications.NotificationTarget
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.storage.SqliteHikiStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Comments in a real editor: a page opened from the Inbox scrolls to the thread it names and highlights the comment
 * for 2 s (notifications-api.md, `InboxPageTargets`); @mentions in page text show as "@Name" chips (comments.md §6).
 */
@OptIn(ExperimentalTestApi::class)
class CommentsEditorUiTest {
    private val dataDirectory = File("build/test-tmp/comments-editor-ui-${System.nanoTime()}").apply { mkdirs() }
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var store: SqliteHikiStore
    private val pageId = PageId.generate()
    private val anna = CommentAuthor("u-anna", "Anna Novak")
    private val annaUuid = "0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70"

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

    private fun ComposeUiTest.show(
        editor: PageEditorState,
        repository: StubCommentsRepository,
        listState: LazyListState,
        contentPadding: PaddingValues = PaddingValues(start = 40.dp, end = 400.dp, top = 16.dp, bottom = 16.dp),
        layout: CommentsGeometry = CommentsGeometry(40.dp, 400.dp, 720.dp, CommentsLane.Cards),
    ): () -> PageComments {
        var shown: PageComments? = null
        setContent {
            HikiTheme(darkTheme = false) {
                val scope = rememberCoroutineScope()
                val comments = remember {
                    PageComments(pageId, repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Trip" }).also { shown = it }
                }
                LaunchedEffect(comments) { comments.collect() }
                PageEditor(
                    editor = editor,
                    pageTitle = { null },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = contentPadding,
                    linkablePages = emptyList(),
                    storedTitle = "Trip",
                    modifier = Modifier.size(1_200.dp, 500.dp),
                    header = { Text("Header") },
                    listState = listState,
                    comments = comments,
                    commentsLayout = layout,
                )
            }
        }
        waitForIdle()
        return { shown!! }
    }

    @Test
    fun openingFromTheInboxScrollsToTheCommentAndHighlightsItForTwoSeconds() = runComposeUiTest {
        val editor = openEditor((1..40).map { "Paragraph $it" })
        val target = editor.blocks[34].id
        val repository = StubCommentsRepository(
            me = CommentAuthor("u-jan", "Jan"),
            rightsOf = { CommentRights(UserId("u-jan"), "Jan", canComment = true, canEdit = true, fullAccess = false) },
        ).apply {
            seed(
                listOf(
                    StubCommentsRepository.stubThread(
                        ThreadId("thread-far"), pageId, CommentLevel.Block, ThreadPlacement.OnBlock(target), anna, 1L,
                        listOf(Comment(CommentId("comment-far"), anna, "Can you check this one?", 1L)),
                    ),
                ),
            )
        }
        val listState = LazyListState()
        val comments = show(editor, repository, listState)
        waitUntil(timeoutMillis = 5_000) { comments().loaded }
        assertEquals(0, listState.firstVisibleItemIndex)

        InboxPageTargets.request(
            PageTargetRequest("workspace", pageId.value, NotificationTarget(threadId = "thread-far", commentId = "comment-far", level = CommentLevel.Block), serial = 1),
        )
        waitUntil(timeoutMillis = 5_000) { comments().highlight?.commentId == CommentId("comment-far") }
        waitUntil(timeoutMillis = 5_000) { listState.firstVisibleItemIndex > 20 }
        assertEquals(ThreadId("thread-far"), comments().activeThreadId)
        assertNull(InboxPageTargets.pending.value)
        // The card is in the margin, next to its block.
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("thread-card-thread-far")).fetchSemanticsNodes().isNotEmpty() }
        // The highlight ends after 2 s.
        mainClock.advanceTimeBy(InboxHighlight.MILLIS + 100)
        waitUntil(timeoutMillis = 5_000) { comments().highlight == null }
    }

    @Test
    fun aBlocksCopiedLinkOpensThePageScrolledToTheBlockAndHighlightsIt() = runComposeUiTest {
        val editor = openEditor((1..40).map { "Paragraph $it" })
        val target = editor.blocks[34].id
        val listState = LazyListState()
        val comments = show(editor, StubCommentsRepository(), listState)
        waitUntil(timeoutMillis = 5_000) { comments().loaded }
        val opened = mutableListOf<PageId>()
        val route = io.hiki.app.editor.PageRoutes.parse(io.hiki.app.editor.blockLink(pageId, target))!!
        runOnIdle { io.hiki.app.editor.PageRoutes.open(route) { opened += it } }
        assertEquals(listOf(pageId), opened)
        waitUntil(timeoutMillis = 5_000) { comments().highlight?.blockId == target }
        waitUntil(timeoutMillis = 5_000) { listState.firstVisibleItemIndex > 20 }
        mainClock.advanceTimeBy(InboxHighlight.MILLIS + 100)
        waitUntil(timeoutMillis = 5_000) { comments().highlight == null }
    }

    @Test
    fun mentionsInPageTextShowAsChips() = runComposeUiTest {
        val editor = openEditor(listOf("Ask [@Anna Novak](hiki:user/$annaUuid) about the bus", "Second"))
        val repository = StubCommentsRepository(rightsOf = { CommentRights(UserId(annaUuid), "Anna Novak", canComment = true, canEdit = true, fullAccess = true) })
        show(editor, repository, LazyListState())
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("@Anna Novak", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(onAllNodes(hasText("hiki:user", substring = true)).fetchSemanticsNodes().isEmpty())
    }

    /**
     * The hover 💬 (roadmap bug: not clickable, flickering, over the text on iPad widths). A page without threads keeps
     * its column centred (PageContent's side padding), not where the margin's geometry puts it with threads: in the
     * test window (1024 dp) the column is 200..920 dp while the geometry's column ends at 780 dp, inside the text. The
     * button must sit right after the block's own text, stay while the pointer moves onto it, and a click opens the
     * block's draft without focusing the block.
     */
    @Test
    fun theHoverCommentButtonSitsAfterTheTextAndAClickOpensTheDraft() = runComposeUiTest {
        val longText = "Paragraph one, long enough to fill the column: " + "the bus leaves at eight and the guide meets us at the station. ".repeat(3)
        val editor = openEditor(listOf(longText.trim(), "Paragraph two"))
        val repository = StubCommentsRepository(
            me = CommentAuthor("u-jan", "Jan"),
            rightsOf = { CommentRights(UserId("u-jan"), "Jan", canComment = true, canEdit = true, fullAccess = false) },
        )
        val endPadding = 104.dp
        val comments = show(
            editor,
            repository,
            LazyListState(),
            contentPadding = PaddingValues(start = 200.dp, end = endPadding, top = 16.dp, bottom = 16.dp),
            layout = CommentsGeometry(60.dp, 244.dp, 720.dp, CommentsLane.Cards),
        )
        waitUntil(timeoutMillis = 5_000) { comments().loaded }
        val text = onNodeWithText(longText.trim())
        text.performMouseInput { moveTo(center) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("block-comment-button")).fetchSemanticsNodes().isNotEmpty() }
        val textBounds = text.fetchSemanticsNode().boundsInRoot
        val button = onNodeWithTag("block-comment-button")
        val buttonBounds = button.fetchSemanticsNode().boundsInRoot
        // After the column (the window less the end padding), never over the text, and on the block's first line.
        val windowRight = onRoot().fetchSemanticsNode().boundsInRoot.right
        val columnEnd = windowRight - with(density) { endPadding.toPx() }
        assertTrue(buttonBounds.left >= columnEnd, "button $buttonBounds, column ends at $columnEnd, text $textBounds")
        assertTrue(buttonBounds.right <= windowRight, "button $buttonBounds outside the window ($windowRight)")
        assertTrue(buttonBounds.left >= textBounds.right, "button $buttonBounds overlaps text $textBounds")
        assertTrue(textBounds.height > buttonBounds.height * 1.5f, "the block should wrap: $textBounds")
        assertTrue(buttonBounds.center.y in textBounds.top..textBounds.center.y, "button $buttonBounds not on the first line of $textBounds")
        // The pointer moves from the text onto the button: it stays (the row's hover covers it).
        button.performMouseInput { moveTo(center) }
        mainClock.advanceTimeBy(500)
        waitForIdle()
        assertTrue(onAllNodes(hasTestTag("block-comment-button")).fetchSemanticsNodes().isNotEmpty())
        button.performMouseInput { click(center) }
        waitUntil(timeoutMillis = 5_000) { comments().draft?.target == CommentTarget.Block(editor.blocks[0].id) }
        assertNull(editor.activeBlockId)
    }
}
