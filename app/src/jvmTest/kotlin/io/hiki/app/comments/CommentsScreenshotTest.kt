package io.hiki.app.comments

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Review screenshots of the comments UI (docs/comments.md; compare with Protiki/comments/comments.html) in
 * build/comments-screenshots/: the open card in the margin, a collapsed one, the panel, the page discussion and the
 * share-or-remove dialog's card, light and dark.
 */
class CommentsScreenshotTest {
    private val outputDirectory = File("build/comments-screenshots").apply { mkdirs() }
    private val page = PageId("page-1")
    private val now = 1_800_000_000_000L
    private val jan = CommentAuthor("u-jan", "Jan")
    private val anna = CommentAuthor("u-anna", "Anna Novak")
    private val ben = CommentAuthor("u-ben", "Ben Okafor")

    private fun repository() = StubCommentsRepository(
        me = jan,
        rightsOf = { CommentRights(UserId("u-jan"), "Jan", canComment = true, canEdit = true, fullAccess = true) },
        clock = { now },
    ).apply {
        seed(
            listOf(
                StubCommentsRepository.stubThread(
                    ThreadId("open"), page, CommentLevel.Text, ThreadPlacement.OnText(BlockId("b1"), 0, 12), anna, now - 7_200_000,
                    listOf(
                        Comment(CommentId("c1"), anna, "Booked the guide for **13 June**. [@Jan](hiki:user/u-jan) can you move the bus?", now - 7_200_000, reactions = listOf(ReactionSummary("👍", 2, mine = true, names = listOf("Jan", "Ben Okafor")))),
                        Comment(CommentId("c2"), ben, "Bus moved to 8:15, see `schedule.pdf`.", now - 1_800_000),
                    ),
                    quote = "hand lenses and the field guide",
                ),
                StubCommentsRepository.stubThread(
                    ThreadId("collapsed"), page, CommentLevel.Block, ThreadPlacement.OnBlock(BlockId("b2")), ben, now - 86_400_000,
                    listOf(
                        Comment(CommentId("c3"), ben, "Should we add a rain plan? The forecast for the Jura changes quickly in June and the trail gets slippery.", now - 86_400_000),
                        Comment(CommentId("c4"), anna, "Yes, I'll draft one.", now - 80_000_000),
                    ),
                ),
                StubCommentsRepository.stubThread(
                    ThreadId("page"), page, CommentLevel.Page, ThreadPlacement.OnPage, anna, now - 300_000,
                    listOf(Comment(CommentId("c5"), anna, "Looks good overall. Let's finalise on Friday.", now - 300_000)),
                ),
                StubCommentsRepository.stubThread(
                    ThreadId("gone"), page, CommentLevel.Text, ThreadPlacement.TextDeleted(BlockId("b3"), 4), ben, now - 600_000,
                    listOf(Comment(CommentId("c6"), ben, "Is this still needed?", now - 600_000)),
                    quote = "Bring the old maps",
                ),
            ),
        )
    }

    @Composable
    private fun Comments(content: @Composable (PageComments) -> Unit) {
        val scope = rememberCoroutineScope()
        val repository = remember { repository() }
        val comments = remember { PageComments(page, repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Field trip to the Jura" }) }
        LaunchedEffect(comments) { comments.collect() }
        content(comments)
    }

    @Test
    fun cardsPanelAndDiscussion() {
        for (dark in listOf(false, true)) {
            shoot("comments-${if (dark) "dark" else "light"}", 1_160, 760, dark) {
                Comments { comments ->
                    comments.activeThreadId = ThreadId("open")
                    Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Column(Modifier.width(360.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            PageDiscussion(comments)
                            comments.thread(ThreadId("open"))?.let { ThreadCard(it, comments, CardPlace.Lane, Modifier.width(CommentsMetrics.CardWidth), now = now) }
                            comments.thread(ThreadId("collapsed"))?.let { ThreadCard(it, comments, CardPlace.Lane, Modifier.width(CommentsMetrics.CardWidth), now = now) }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                CountBadge(2, open = false) {}
                                CountBadge(1, open = true) {}
                                BlockCommentPill(comments, BlockId("b2"))
                            }
                        }
                        CommentsPanel(comments, onClose = {})
                        Box(Modifier.width(360.dp)) {
                            LaunchedEffect(Unit) { comments.start(CommentTarget.Text(BlockId("b1"), 0, 12), quote = "hand lenses") }
                            DraftCard(comments, CardPlace.Panel)
                        }
                    }
                }
            }
        }
    }

    private fun shoot(name: String, widthDp: Int, heightDp: Int, dark: Boolean, content: @Composable () -> Unit) {
        val scale = 1.5f
        val scene = ImageComposeScene(width = (widthDp * scale).toInt(), height = (heightDp * scale).toInt(), density = Density(scale)) {
            HikiTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerLowest)) { content() }
            }
        }
        try {
            // The repository's flows reach the state over a few frames.
            for (frame in 0..5) scene.render(frame * 100_000_000L).close()
            scene.render(1_000_000_000L).use { image ->
                val file = File(outputDirectory, "$name.png")
                file.writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
                assertTrue(file.length() > 0)
            }
        } finally {
            scene.close()
        }
    }
}
