package io.hiki.app.comments

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The comments UI against the in-memory test repository (StubCommentsRepository) (docs/comments.md §3, §5, §6): replying with Ctrl+Enter,
 * Full access deleting others' comments only once resolved, read only for Can view, the panel's filters and "Not on
 * the page", and the @ menu's "No access" people with the share-or-remove dialog.
 */
@OptIn(ExperimentalTestApi::class)
class CommentsUiTest {
    private val page = PageId("page-1")
    private val block = BlockId("block-1")
    private val me = CommentAuthor("u-jan", "Jan")
    private val anna = CommentAuthor("u-anna", "Anna Novak")
    private val now = 1_800_000_000_000L
    private val messages = mutableListOf<String>()

    private fun repository(canComment: Boolean = true, fullAccess: Boolean = true) = StubCommentsRepository(
        me = me,
        people = listOf(
            MentionCandidate(UserId("u-tom"), "Tom Berg", "tom", hasAccess = false),
            MentionCandidate(UserId("u-anna"), "Anna Novak", "anna", hasAccess = true),
        ),
        rightsOf = { CommentRights(UserId(me.id), me.displayName, canComment = canComment, canEdit = canComment, fullAccess = fullAccess) },
        clock = { now },
    ).apply {
        seed(
            listOf(
                StubCommentsRepository.stubThread(
                    ThreadId("thread-anna"), page, CommentLevel.Block, ThreadPlacement.OnBlock(block), anna, now - 7_200_000,
                    listOf(Comment(CommentId("comment-anna"), anna, "Booked the guide. [@Jan](hiki:user/u-jan) can you move the bus?", now - 7_200_000)),
                ),
                StubCommentsRepository.stubThread(
                    ThreadId("thread-orphan"), page, CommentLevel.Block, ThreadPlacement.Orphaned, anna, now - 3_600_000,
                    listOf(Comment(CommentId("comment-orphan"), anna, "Is this still needed?", now - 3_600_000)),
                    orphanText = "Bring hand lenses",
                ),
            ),
        )
    }

    @Composable
    private fun Host(repository: StubCommentsRepository, content: @Composable (PageComments) -> Unit) {
        HikiTheme(darkTheme = false) {
            val scope = rememberCoroutineScope()
            val comments = remember {
                PageComments(page, repository, scope, messages = { message, _, _ -> messages += message }, copyText = {}, pageTitle = { "Field trip to the Jura" })
            }
            LaunchedEffect(comments) { comments.collect() }
            Box(Modifier.size(900.dp, 900.dp)) { content(comments) }
            comments.mentionShare?.let { MentionShareDialog(it) }
        }
    }

    @Test
    fun fullAccessDeletesOthersCommentsOnlyOnceResolved() = runComposeUiTest {
        val repository = repository()
        setContent {
            Host(repository) { comments ->
                comments.threads.firstOrNull { it.id.value == "thread-anna" }?.let { ThreadCard(it, comments, CardPlace.Panel, now = now) }
            }
        }
        waitUntil { onAllNodesWithTag("comment-menu-comment-anna").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("comment-menu-comment-anna").performClick()
        onNodeWithTag("comment-delete").assertIsNotEnabled()
        onNodeWithText("Resolve the thread first").assertExists()
        onNodeWithText("Copy link").performClick()

        onNodeWithTag("resolve-thread-anna").performClick()
        waitUntil { repository.snapshot.first { it.id.value == "thread-anna" }.resolved }
        onNodeWithTag("reopen-thread-anna").assertExists()
        onNodeWithTag("comment-menu-comment-anna").performClick()
        onNodeWithTag("comment-delete").assertIsEnabled().performClick()
        waitUntil { repository.snapshot.none { it.id.value == "thread-anna" } }
        assertTrue("Thread deleted" in messages)
    }

    @Test
    fun replyWithControlEnter() = runComposeUiTest {
        val repository = repository()
        setContent {
            Host(repository) { comments ->
                comments.activeThreadId = ThreadId("thread-anna")
                comments.threads.firstOrNull { it.id.value == "thread-anna" }?.let { ThreadCard(it, comments, CardPlace.Lane, now = now) }
            }
        }
        waitUntil { onAllNodesWithTag("comment-field").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("comment-field").performTextInput("I will")
        onNodeWithTag("comment-field").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Enter) } }
        waitUntil { repository.snapshot.first { it.id.value == "thread-anna" }.comments.size == 2 }
        assertEquals("I will", repository.snapshot.first { it.id.value == "thread-anna" }.comments.last().body)
    }

    @Test
    fun canViewReadsOnly() = runComposeUiTest {
        val repository = repository(canComment = false, fullAccess = false)
        setContent {
            Host(repository) { comments ->
                comments.threads.firstOrNull { it.id.value == "thread-anna" }?.let { ThreadCard(it, comments, CardPlace.Popover, now = now) }
            }
        }
        waitUntil { onAllNodesWithText("You can view, but not comment").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, onAllNodesWithTag("comment-field").fetchSemanticsNodes().size)
        assertEquals(0, onAllNodesWithTag("resolve-thread-anna").fetchSemanticsNodes().size)
    }

    @Test
    fun panelFiltersAndNotOnThePage() = runComposeUiTest {
        val repository = repository()
        setContent { Host(repository) { comments -> CommentsPanel(comments, onClose = {}) } }
        waitUntil { onAllNodesWithText("Not on the page").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Open · 2").assertExists()
        onNodeWithText("Block deleted").assertExists()
        onNodeWithText("Bring hand lenses").assertExists()
        onNodeWithTag("comments-filter-resolved").performClick()
        onNodeWithText("No resolved threads").assertExists()
    }

    @Test
    fun mentioningSomeoneWithoutAccessAsksToShare() = runComposeUiTest {
        val repository = repository()
        setContent {
            Host(repository) { comments ->
                LaunchedEffect(Unit) { comments.start(CommentTarget.Block(block)) }
                Column { DraftCard(comments, CardPlace.Panel) }
            }
        }
        waitUntil { onAllNodesWithTag("comment-field").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("comment-field").performTextInput("Hi @")
        waitUntil { onAllNodesWithTag("mention-u-tom").fetchSemanticsNodes().isNotEmpty() }
        // People without access sort last and carry the chip.
        onNodeWithText("No access").assertExists()
        onNodeWithTag("mention-u-tom").performClick()
        waitUntil { onAllNodesWithText("Share this page with Tom?").fetchSemanticsNodes().isNotEmpty() }
        onNode(hasText("Can view · this page and its subpages")).assertExists()
        onNodeWithTag("mention-share-confirm").performClick()
        waitUntil { repository.sharedForMention.isNotEmpty() }
        waitUntil { messages.any { it.startsWith("Shared with Tom Berg") } }
        onNode(hasTestTag("comment-field")).assertExists()
    }

    /**
     * The page discussion (comments.md §3 "Page discussion"): 8 dp under what is above it (the chips), one `surfaceContainer`
     * container with 8 dp padding, a segmented list inside (2 dp gaps) with "Show N more" first and "Add comment" last.
     */
    @Test
    fun pageDiscussionIsASegmentedListInAContainer() = runComposeUiTest {
        val repository = repository().apply {
            seed(
                (1..3).map { index ->
                    StubCommentsRepository.stubThread(
                        ThreadId("page-$index"), page, CommentLevel.Page, ThreadPlacement.OnPage, anna, now - index * 60_000L,
                        listOf(Comment(CommentId("page-comment-$index"), anna, "Page comment $index", now - index * 60_000L)),
                    )
                },
            )
        }
        setContent {
            Host(repository) { comments ->
                Column {
                    Box(Modifier.size(200.dp, 32.dp).testTag("chips-stand-in"))
                    PageDiscussion(comments)
                }
            }
        }
        waitUntil { onAllNodesWithTag("discussion-composer").fetchSemanticsNodes().isNotEmpty() }
        fun bounds(tag: String) = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val chips = bounds("chips-stand-in")
        val container = bounds("page-discussion")
        val more = bounds("discussion-show-more")
        val composer = bounds("discussion-composer")
        val cards = onAllNodes(hasTestTagPrefix("thread-card-"), useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }.sortedBy { it.top }
        val density = this.density.density
        fun dp(px: Float) = px / density
        println("MEASURE | discussion top gap ${dp(container.top - chips.bottom)} | cards ${cards.size}")
        assertEquals(8f, dp(container.top - chips.bottom), 0.5f, "a little air between the chips and the discussion")
        assertEquals(8f, dp(more.top - container.top), 0.5f, "the container's 8 dp padding above the first segment")
        assertEquals(8f, dp(container.bottom - composer.bottom), 0.5f, "\"Add comment\" is the lowest segment")
        assertEquals(8f, dp(composer.left - container.left), 0.5f, "segments are inset 8 dp")
        assertEquals(2, cards.size, "collapsed to the latest two threads")
        val segments = listOf(more) + cards + listOf(composer)
        segments.zipWithNext().forEach { (upper, lower) -> assertEquals(2f, dp(lower.top - upper.bottom), 0.5f, "2 dp between segments") }
        onNodeWithText("Add comment").assertExists()
    }

    private fun hasTestTagPrefix(prefix: String) = androidx.compose.ui.test.SemanticsMatcher("test tag starts with $prefix") { node ->
        node.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }

    private fun androidx.compose.ui.test.ComposeUiTest.onAllNodesWithText(text: String) = onAllNodes(hasText(text))
}
