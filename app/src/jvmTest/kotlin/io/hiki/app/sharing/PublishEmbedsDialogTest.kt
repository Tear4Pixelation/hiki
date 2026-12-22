package io.hiki.app.sharing

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import io.hiki.app.publish.PublishScope
import io.hiki.app.publish.StubPublishBackend
import io.hiki.app.publish.UnpublishedEmbedSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Some embedded pages aren't published" before publishing (docs/embeds.md §6.3, decided). */
@OptIn(ExperimentalTestApi::class)
class PublishEmbedsDialogTest {
    private val now = 1_764_300_000_000L

    private class PageOpeningHost : ShareDialogHost by RecordingShareHost() {
        val opened = mutableListOf<String>()
        override val opensPages: Boolean get() = true
        override fun openPage(pageId: String) {
            opened += pageId
        }
    }

    private val sources = listOf(
        UnpublishedEmbedSource("p-notes", "Release notes", listOf("Team")),
        UnpublishedEmbedSource("p-roadmap", "Roadmap", listOf("Team", "Planning")),
        UnpublishedEmbedSource("p-hidden", null),
    )

    private fun publishState(host: ShareDialogHost, embeds: List<UnpublishedEmbedSource> = sources): SharePublishState {
        val backend = StubPublishBackend(now = { now })
        backend.preflightOf = { scope: PublishScope -> StubPublishBackend.defaultPreflight(scope).copy(unpublishedEmbeds = embeds) }
        return SharePublishState(backend, "p-docs", "Weekly sync", host, CoroutineScope(SupervisorJob() + Dispatchers.Unconfined), now = { now }, slugCheckDelayMillis = 0)
            .also { it.ensureLoaded() }
    }

    @Test
    fun lookAtThemFirstCancelsAndPublishAnywayPublishes() {
        val host = PageOpeningHost()
        val publish = publishState(host)
        publish.startForm()
        publish.publish()
        val dialog = assertIs<PublishDialog.UnpublishedEmbeds>(publish.dialog)
        assertEquals(sources, dialog.sources)
        assertEquals("v2.3", publish.liveVersion?.label, "nothing published yet")
        // A row opens its page; one the publisher can't open does nothing.
        publish.openEmbeddedPage(sources[0])
        publish.openEmbeddedPage(sources[2])
        assertEquals(listOf("p-notes"), host.opened)
        // Look at them first: the Publish tab stays as it was.
        publish.closeDialog()
        assertNull(publish.dialog)
        assertEquals("v2.3", publish.liveVersion?.label)
        assertTrue(publish.draft != null, "the form is still open")
        // Every publish asks again; Publish anyway publishes.
        publish.publish()
        assertIs<PublishDialog.UnpublishedEmbeds>(publish.dialog)
        publish.publishAnyway()
        assertNull(publish.dialog)
        assertEquals("v2.4", publish.liveVersion?.label)
    }

    @Test
    fun withoutSuchEmbedsThereIsNoDialog() {
        val publish = publishState(PageOpeningHost(), embeds = emptyList())
        publish.startForm()
        publish.publish()
        assertNull(publish.dialog)
        assertEquals("v2.4", publish.liveVersion?.label)
    }

    internal fun ComposeUiTest.showDialog(dark: Boolean): SharePublishState {
        val publish = publishState(PageOpeningHost())
        publish.startForm()
        publish.publish()
        setContent {
            io.hiki.app.theme.HikiTheme(darkTheme = dark) {
                val colors = androidx.compose.material3.MaterialTheme.colorScheme
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
                    (publish.dialog as? PublishDialog.UnpublishedEmbeds)?.let { open -> UnpublishedEmbedsDialog(publish, open.sources) }
                }
            }
        }
        waitForIdle()
        return publish
    }

    @Test
    fun theDialogNamesWhatItMayAndCountsTheRest() = runDesktopComposeUiTest(width = 900, height = 700) {
        val publish = showDialog(dark = false)
        onNodeWithText("Some embedded pages aren't published").assertExists()
        onNodeWithText("Weekly sync embeds blocks from 3 pages", substring = true).assertExists()
        assertEquals(2, onAllNodes(hasTestTag("publish-embeds-row"), useUnmergedTree = true).fetchSemanticsNodes().size)
        onNodeWithText("and 1 page you can't open").assertExists()
        onNodeWithTag("publish-embeds-look").performClick()
        waitForIdle()
        assertNull(publish.dialog)
    }
}
