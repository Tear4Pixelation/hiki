package io.hiki.app.embeds

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import io.hiki.app.comments.Comment
import io.hiki.app.comments.CommentAuthor
import io.hiki.app.comments.CommentRights
import io.hiki.app.comments.CommentsGeometry
import io.hiki.app.comments.CommentsLane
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
import io.hiki.core.notifications.CommentLevel
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Review screenshots of the editing tools and comments inside an embed (docs/embeds.md §5 A, §6.1), light and dark,
 * into build/embeds-screenshots/: the slash menu at an embedded block, the formatting bar over a selection in an
 * embed, and a comment thread on embedded text (the source page's thread in the host's margin).
 */
@OptIn(ExperimentalTestApi::class)
class EmbedToolsScreenshotTest {
    private val fixture = EmbedFixture("embed-tools-shots")
    private val outputDirectory = File("build/embeds-screenshots").apply { mkdirs() }
    private lateinit var source: List<Block>

    @AfterTest
    fun cleanUp() = fixture.close()

    /** The window and its popups (each a root of its own), drawn at their places. */
    private fun ComposeUiTest.capture(name: String) {
        waitForIdle()
        val roots = onAllNodes(isRoot())
        val count = roots.fetchSemanticsNodes().size
        val base = roots[0].captureToImage().toAwtImage()
        val image = java.awt.image.BufferedImage(base.width, base.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        graphics.drawImage(base, 0, 0, null)
        for (index in 1 until count) {
            val root = roots[index]
            val bounds = root.fetchSemanticsNode().boundsInWindow
            graphics.drawImage(root.captureToImage().toAwtImage(), bounds.left.toInt(), bounds.top.toInt(), null)
        }
        graphics.dispose()
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(image, "png", file)
        assertTrue(file.length() > 0)
    }

    private fun hostTexts(blocks: List<Block>): List<String> {
        source = blocks
        return listOf("Agenda for **Monday**", EmbedFixture.embedText(fixture.sourceId, blocks, 0, 3), "Questions from the team")
    }

    private fun ComposeUiTest.caretInto(host: PageEditorState, index: Int): PageEditorState {
        val editor = host.embeds!!.source(fixture.sourceId)!!.editor!!
        onNodeWithTag(embeddedBlockTag(source[index].id)).performClick()
        waitForIdle()
        runOnIdle {
            editor.blockField.edit { selection = TextRange(length) }
            editor.syncFromField()
        }
        waitForIdle()
        return editor
    }

    private fun ComposeUiTest.slashMenu(dark: Boolean) {
        val host = fixture.open(::hostTexts)
        showPage(fixture, host, dark = dark)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        caretInto(host, 2)
        onNode(isFocused() and hasSetTextAction()).performTextInput(" /")
        waitForIdle()
        capture(if (dark) "embed-slash-menu-dark" else "embed-slash-menu-light")
    }

    @Test
    fun slashMenuLight() = runComposeUiTest { slashMenu(dark = false) }

    @Test
    fun slashMenuDark() = runComposeUiTest { slashMenu(dark = true) }

    private fun ComposeUiTest.formattingBar(dark: Boolean) {
        val host = fixture.open(::hostTexts)
        showPage(fixture, host, dark = dark)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        val editor = caretInto(host, 1)
        // "Faster sync on **slow** networks": select "Faster sync".
        runOnIdle {
            editor.blockField.edit { selection = TextRange(0, 11) }
            editor.syncFromField()
        }
        mainClock.advanceTimeBy(500)
        capture(if (dark) "embed-formatting-bar-dark" else "embed-formatting-bar-light")
    }

    @Test
    fun formattingBarLight() = runComposeUiTest { formattingBar(dark = false) }

    @Test
    fun formattingBarDark() = runComposeUiTest { formattingBar(dark = true) }

    private fun ComposeUiTest.commentThread(dark: Boolean) {
        val anna = CommentAuthor("u-anna", "Anna Novak")
        val repository = StubCommentsRepository(
            me = CommentAuthor("u-jan", "Jan"),
            rightsOf = { CommentRights(UserId("u-jan"), "Jan", canComment = true, canEdit = true, fullAccess = false) },
        )
        val host = fixture.open(::hostTexts)
        repository.seed(
            listOf(
                StubCommentsRepository.stubThread(
                    ThreadId("t-offline"), fixture.sourceId, CommentLevel.Text, ThreadPlacement.OnText(source[2].id, 2, 16), anna, 1L,
                    listOf(
                        Comment(CommentId("c-1"), anna, "Is offline search in 2.4 already, or only the index?", 1L),
                        Comment(CommentId("c-2"), CommentAuthor("u-jan", "Jan"), "Both. The index ships with it.", 2L),
                    ),
                    quote = "Offline search",
                ),
            ),
        )
        var shown: PageComments? = null
        setContent {
            HikiTheme(darkTheme = dark) {
                val scope = rememberCoroutineScope()
                val comments = remember {
                    PageComments(fixture.hostId, repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Weekly sync" }).also { shown = it }
                }
                LaunchedEffect(comments) { comments.collect() }
                PageEditor(
                    editor = host,
                    pageTitle = { fixture.titles[it] },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(start = 40.dp, end = 380.dp, top = 16.dp, bottom = 16.dp),
                    linkablePages = fixture.titles.map { (id, title) -> LinkablePage(id, title) },
                    storedTitle = "Weekly sync",
                    modifier = Modifier.size(1_000.dp, 640.dp).background(if (dark) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surface),
                    header = { Text("Team / Weekly sync", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) },
                    comments = comments,
                    commentsLayout = CommentsGeometry(40.dp, 380.dp, 580.dp, CommentsLane.Cards),
                )
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("thread-card-t-offline")).fetchSemanticsNodes().isNotEmpty() }
        // The thread open (its strong tint on "Offline search").
        runOnIdle { shown!!.embeddedFor(fixture.sourceId)!!.activate(ThreadId("t-offline")) }
        capture(if (dark) "embed-comment-thread-dark" else "embed-comment-thread-light")
    }

    @Test
    fun commentThreadLight() = runComposeUiTest { commentThread(dark = false) }

    @Test
    fun commentThreadDark() = runComposeUiTest { commentThread(dark = true) }
}
