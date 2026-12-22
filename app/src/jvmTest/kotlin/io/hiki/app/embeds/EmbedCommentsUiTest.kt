package io.hiki.app.embeds

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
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
import io.hiki.app.comments.Comment
import io.hiki.app.comments.CommentAuthor
import io.hiki.app.comments.CommentRights
import io.hiki.app.comments.CommentTarget
import io.hiki.app.comments.CommentsGeometry
import io.hiki.app.comments.CommentsLane
import io.hiki.app.comments.CommentsPanel
import io.hiki.app.comments.PageComments
import io.hiki.app.comments.StubCommentsRepository
import io.hiki.app.comments.ThreadPlacement
import io.hiki.app.editor.LinkablePage
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.embeddedBlockTag
import io.hiki.app.theme.HikiTheme
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.Block
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Comments on blocks inside an embed (docs/embeds.md §6.1, user decision 2026-12-04): the threads belong to the source
 * page and are anchored to its blocks; the host page's comment layer shows them at the embedded blocks and its panel
 * lists them under "In embedded blocks · *Title*"; the shortcut and the formatting bar's Comment start a thread on the
 * source; the viewer's access on the source decides (Can comment), and who can't see the source sees nothing.
 */
@OptIn(ExperimentalTestApi::class)
class EmbedCommentsUiTest {
    private val fixture = EmbedFixture("embed-comments")
    private val anna = CommentAuthor("u-anna", "Anna Novak")

    @AfterTest
    fun cleanUp() = fixture.close()

    private lateinit var source: List<Block>

    private fun rights(canComment: Boolean = true) = CommentRights(UserId("u-jan"), "Jan", canComment = canComment, canEdit = true, fullAccess = false)

    private fun thread(id: String, pageId: PageId, placement: ThreadPlacement, body: String = "Is this in 2.4 already?") =
        StubCommentsRepository.stubThread(
            ThreadId(id), pageId, CommentLevel.Text, placement, anna, 1L, listOf(Comment(CommentId("$id-c"), anna, body, 1L)), quote = "Offline",
        )

    /** Host "Before", an embed of source blocks 2–4 (or of [embedOf]), "After"; the host's comments and panel beside it. */
    private fun ComposeUiTest.openHost(
        repository: StubCommentsRepository,
        embedOf: PageId? = null,
        panel: Boolean = true,
    ): Pair<PageEditorState, () -> PageComments> {
        val host = fixture.open { blocks ->
            source = blocks
            val embed = if (embedOf != null) EmbedFixture.wholePageText(embedOf) else EmbedFixture.embedText(fixture.sourceId, blocks, 1, 3)
            listOf("Before", embed, "After")
        }
        var shown: PageComments? = null
        setContent {
            HikiTheme(darkTheme = false) {
                val scope = rememberCoroutineScope()
                val comments = remember {
                    PageComments(fixture.hostId, repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Weekly sync" }).also { shown = it }
                }
                LaunchedEffect(comments) { comments.collect() }
                Row(Modifier.background(MaterialTheme.colorScheme.surface)) {
                    PageEditor(
                        editor = host,
                        pageTitle = { fixture.titles[it] },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(start = 24.dp, end = 360.dp, top = 16.dp, bottom = 16.dp),
                        linkablePages = fixture.titles.map { (id, title) -> LinkablePage(id, title) },
                        storedTitle = "Weekly sync",
                        modifier = Modifier.size(640.dp, 640.dp),
                        header = { Text("Team / Weekly sync") },
                        comments = comments,
                        commentsLayout = CommentsGeometry(24.dp, 360.dp, 256.dp, CommentsLane.Cards),
                    )
                    if (panel) CommentsPanel(comments, onClose = {})
                }
            }
        }
        waitForIdle()
        if (embedOf == null) waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        waitUntil(timeoutMillis = 5_000) { shown?.loaded == true }
        return host to { shown!! }
    }

    private fun sourceEditor(host: PageEditorState): PageEditorState = host.embeds!!.source(fixture.sourceId)!!.editor!!

    /** Clicks embedded block [index] and selects [start]..[end] of its text in the source's editor. */
    private fun ComposeUiTest.select(host: PageEditorState, index: Int, start: Int, end: Int): PageEditorState {
        val editor = sourceEditor(host)
        onNodeWithTag(embeddedBlockTag(source[index].id)).performClick()
        waitForIdle()
        assertEquals(source[index].id, runOnIdle { editor.activeBlockId })
        runOnIdle {
            editor.blockField.edit { selection = TextRange(start, end) }
            editor.syncFromField()
        }
        waitForIdle()
        return editor
    }

    private fun ComposeUiTest.commentShortcut() {
        // A read-only field (Can comment) has no text input, but it has the focus and the keys.
        onNode(isFocused()).performKeyInput { withKeyDown(Key.CtrlLeft) { withKeyDown(Key.ShiftLeft) { pressKey(Key.M) } } }
        waitForIdle()
    }

    @Test
    fun theSourcesThreadsOnEmbeddedBlocksShowInTheHostsMarginAndPanel() = runComposeUiTest {
        val repository = StubCommentsRepository(rightsOf = { rights() })
        // One thread on an embedded block, one on a source block the embed doesn't show.
        val (_, comments) = openHost(repository)
        repository.seed(
            listOf(
                thread("t-shown", fixture.sourceId, ThreadPlacement.OnText(source[2].id, 2, 9)),
                thread("t-elsewhere", fixture.sourceId, ThreadPlacement.OnText(source[0].id, 3, 10), body = "Not shown here"),
            ),
        )
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("thread-card-t-shown")).fetchSemanticsNodes().size == 2 }
        // In the margin beside its embedded line, and in the panel's group.
        val lane = onAllNodes(hasTestTag("thread-card-t-shown")).fetchSemanticsNodes().map { it.boundsInWindow }.filter { it.width > 0f }.minBy { it.left }
        val block = onNodeWithTag(embeddedBlockTag(source[2].id)).fetchSemanticsNode().boundsInWindow
        assertTrue(kotlin.math.abs(lane.top - block.top) < 40f, "card $lane beside block $block")
        onNodeWithText("In embedded blocks · Release notes").assertExists()
        onNodeWithText("Not shown here").assertDoesNotExist()
        assertNotNull(runOnIdle { comments().embeddedFor(fixture.sourceId) })
        onNodeWithText("Open · 1").assertExists()
    }

    @Test
    fun theCommentShortcutInsideAnEmbedWritesAThreadOnTheSourcePage() = runComposeUiTest {
        val repository = StubCommentsRepository(rightsOf = { rights() })
        val (host, comments) = openHost(repository)
        select(host, 2, 2, 9)
        commentShortcut()
        val sourceComments = assertNotNull(runOnIdle { comments().embeddedFor(fixture.sourceId) })
        assertEquals(CommentTarget.Text(source[2].id, 2, 9), runOnIdle { sourceComments.draft?.target })
        assertNull(runOnIdle { comments().draft }, "not a thread of the host page")
        assertTrue(onAllNodes(hasTestTag("draft-card")).fetchSemanticsNodes().isNotEmpty())
        runOnIdle {
            sourceComments.draftField.edit { replace(0, length, "Ship it in 2.5?") }
            sourceComments.postDraft()
        }
        waitUntil(timeoutMillis = 5_000) { repository.snapshot.isNotEmpty() }
        val written = repository.snapshot.single()
        assertEquals(fixture.sourceId, written.pageId)
        assertEquals(ThreadPlacement.OnText(source[2].id, 2, 9), written.placement)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("thread-card-${written.id.value}")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun theFormattingBarsCommentWorksInsideAnEmbed() = runComposeUiTest {
        val repository = StubCommentsRepository(rightsOf = { rights() })
        val (host, comments) = openHost(repository, panel = false)
        select(host, 2, 2, 9)
        mainClock.advanceTimeBy(500)
        waitForIdle()
        onNodeWithTag("bar-comment").performClick()
        waitForIdle()
        val sourceComments = assertNotNull(runOnIdle { comments().embeddedFor(fixture.sourceId) })
        assertEquals(CommentTarget.Text(source[2].id, 2, 9), runOnIdle { sourceComments.draft?.target })
    }

    @Test
    fun withoutCommentOnTheSourceNothingStartsThere() = runComposeUiTest {
        val repository = StubCommentsRepository(rightsOf = { pageId -> rights(canComment = pageId != fixture.sourceId) })
        val (host, comments) = openHost(repository, panel = false)
        select(host, 2, 2, 9)
        mainClock.advanceTimeBy(500)
        waitForIdle()
        // The bar offers no Comment for the source's text, and the shortcut starts nothing (on neither page).
        onNodeWithTag("bar-comment").assertDoesNotExist()
        commentShortcut()
        assertNull(runOnIdle { comments().embeddedFor(fixture.sourceId)?.draft })
        assertNull(runOnIdle { comments().draft })
        assertTrue(repository.snapshot.isEmpty())
    }

    @Test
    fun resolvingFromTheHostResolvesTheSourcesThread() = runComposeUiTest {
        val repository = StubCommentsRepository(rightsOf = { rights() })
        val (_, comments) = openHost(repository, panel = false)
        repository.seed(listOf(thread("t-shown", fixture.sourceId, ThreadPlacement.OnText(source[2].id, 2, 9))))
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("thread-card-t-shown")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("thread-card-t-shown").performClick()
        waitForIdle()
        assertEquals(ThreadId("t-shown"), runOnIdle { comments().embeddedFor(fixture.sourceId)?.activeThreadId })
        onNodeWithTag("resolve-t-shown").performClick()
        waitUntil(timeoutMillis = 5_000) { repository.snapshot.single().resolved }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("thread-card-t-shown")).fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun whoCanOnlyCommentOnTheSourcePutsTheCaretThereAndComments() = runComposeUiTest {
        fixture.onOpen = { editing -> editing.canEditPage = { pageId -> pageId != fixture.sourceId } }
        val repository = StubCommentsRepository(rightsOf = { rights() })
        val (host, comments) = openHost(repository, panel = false)
        val editor = select(host, 2, 2, 9)
        assertTrue(runOnIdle { editor.readOnly }, "the source stays read only")
        onNodeWithText("From Release notes").assertExists()
        commentShortcut()
        assertEquals(CommentTarget.Text(source[2].id, 2, 9), runOnIdle { comments().embeddedFor(fixture.sourceId)?.draft?.target })
    }

    @Test
    fun theMentionMenuWorksInAnEmbeddedBlockWithTheSourcesPeople() = runComposeUiTest {
        val annaUuid = "0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70"
        val repository = StubCommentsRepository(
            people = listOf(io.hiki.app.comments.MentionCandidate(UserId(annaUuid), "Anna Novak", "anna", hasAccess = true)),
            rightsOf = { rights() },
        )
        val (host, _) = openHost(repository, panel = false)
        val editor = select(host, 2, 16, 16)
        onNode(isFocused() and hasSetTextAction()).performTextInput(" @An")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("mention-$annaUuid")).fetchSemanticsNodes().isNotEmpty() }
        onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        runOnIdle { kotlinx.coroutines.runBlocking { editor.flush() } }
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks()[2].text.contains("hiki:user/$annaUuid") }
        assertEquals(3, fixture.hostTexts().size)
    }

    @Test
    fun whoCantSeeTheSourceSeesNoneOfItsThreads() = runComposeUiTest {
        // The embed names a page this device holds no row of: "You can't see this content".
        val hidden = PageId.generate()
        val repository = StubCommentsRepository(rightsOf = { rights() })
        repository.seed(listOf(thread("t-hidden", hidden, ThreadPlacement.OnBlock(io.hiki.core.model.BlockId.generate()), body = "SECRET")))
        val (_, comments) = openHost(repository, embedOf = hidden)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("You can't see this content")).fetchSemanticsNodes().isNotEmpty() }
        assertNull(runOnIdle { comments().embeddedFor(hidden) })
        onNodeWithText("SECRET", substring = true).assertDoesNotExist()
        onNodeWithText("In embedded blocks", substring = true).assertDoesNotExist()
    }
}
