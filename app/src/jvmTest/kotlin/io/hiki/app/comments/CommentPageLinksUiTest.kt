package io.hiki.app.comments

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.LinkablePage
import io.hiki.app.theme.HikiTheme
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Roadmap "Link Pages from Comments": `[[` in a comment field opens the page menu and writes `[Title](hiki:page/<id>)`;
 * a comment shows a link's current title, and "No access" for a page the viewer can't see (never the stored title).
 */
@OptIn(ExperimentalTestApi::class)
class CommentPageLinksUiTest {
    private val page = PageId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f73")
    private val roadmap = PageId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70")
    private val secret = PageId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f71")
    private val block = BlockId("block-1")
    private val me = CommentAuthor("u-jan", "Jan")
    private val now = 1_800_000_000_000L
    private val linkPages = CommentLinkPages(listOf(LinkablePage(page, "Field trip"), LinkablePage(roadmap, "Roadmap 2027")))

    private fun repository() = StubCommentsRepository(
        me = me,
        rightsOf = { CommentRights(UserId(me.id), me.displayName, canComment = true, canEdit = true, fullAccess = true) },
        clock = { now },
    ).apply {
        seed(
            listOf(
                StubCommentsRepository.stubThread(
                    ThreadId("thread-links"), page, CommentLevel.Block, ThreadPlacement.OnBlock(block), me, now - 60_000,
                    listOf(Comment(CommentId("comment-links"), me, "See [Roadmap](hiki:page/${roadmap.value}) and [Salary bands](hiki:page/${secret.value})", now - 60_000)),
                ),
            ),
        )
    }

    @Composable
    private fun Host(repository: StubCommentsRepository, content: @Composable (PageComments) -> Unit) {
        HikiTheme(darkTheme = false) {
            val scope = rememberCoroutineScope()
            val comments = remember {
                PageComments(page, repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Field trip" }).also { it.ownLinkPages = linkPages }
            }
            LaunchedEffect(comments) { comments.collect() }
            Box(Modifier.size(900.dp, 900.dp)) { content(comments) }
        }
    }

    @Test
    fun doubleBracketPicksAPageAndWritesItsLink() = runComposeUiTest {
        var shown: PageComments? = null
        setContent {
            Host(repository()) { comments ->
                shown = comments
                LaunchedEffect(Unit) { comments.start(CommentTarget.Block(block)) }
                Column { DraftCard(comments, CardPlace.Panel) }
            }
        }
        waitUntil { onAllNodesWithTag("comment-field").fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("comment-field").performTextInput("Look at [[road")
        waitUntil { onAllNodesWithTag(commentPageLinkRowTag(roadmap)).fetchSemanticsNodes().isNotEmpty() }
        // The current page is not offered.
        assertEquals(0, onAllNodesWithTag(commentPageLinkRowTag(page)).fetchSemanticsNodes().size)
        onNodeWithTag(commentPageLinkRowTag(roadmap)).performClick()
        waitForIdle()
        assertEquals("Look at [Roadmap 2027](hiki:page/${roadmap.value}) ", shown!!.draftField.text.toString())
        waitUntil { onAllNodesWithTag("comment-page-link-menu").fetchSemanticsNodes().isEmpty() }
    }

    @Test
    fun aCommentShowsCurrentTitlesAndNoAccess() = runComposeUiTest {
        setContent {
            Host(repository()) { comments ->
                comments.threads.firstOrNull()?.let { ThreadCard(it, comments, CardPlace.Panel, now = now) }
            }
        }
        waitUntil { onAllNodesWithText("See Roadmap 2027 and No access").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, onAllNodesWithText("Salary bands", substring = true).fetchSemanticsNodes().size)
    }
}
