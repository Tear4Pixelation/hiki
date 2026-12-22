package io.hiki.app.embeds

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import io.hiki.app.editor.EmbedRequest
import io.hiki.core.model.PageId
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Review screenshots of select mode and embeds (mockups/embeds.html), light and dark, into
 * build/embeds-screenshots/: the card, the no-access state, select mode with its toolbar, the range picker.
 */
@OptIn(ExperimentalTestApi::class)
class EmbedScreenshotTest {
    private val fixture = EmbedFixture("embed-shots")
    private val outputDirectory = File("build/embeds-screenshots").apply { mkdirs() }

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun ComposeUiTest.capture(name: String) {
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(outputDirectory, "$name.png"))
    }

    private fun ComposeUiTest.card(dark: Boolean) {
        val hidden = PageId.generate()
        val editor = fixture.open { source ->
            listOf(
                "Agenda for **Monday**",
                EmbedFixture.embedText(fixture.sourceId, source, 0, 3),
                "Questions from the team",
                EmbedFixture.wholePageText(hidden),
                "Next sync on Thursday",
            )
        }
        showPage(fixture, editor, dark = dark)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("You can't see this content")).fetchSemanticsNodes().isNotEmpty() }
        capture(if (dark) "embed-card-dark" else "embed-card-light")
    }

    @Test
    fun cardLight() = runComposeUiTest { card(dark = false) }

    @Test
    fun cardDark() = runComposeUiTest { card(dark = true) }

    private fun ComposeUiTest.selectMode(dark: Boolean) {
        val editor = fixture.open { listOf("Agenda for **Monday**", "## Decisions", "Ship the *beta* on Friday", "- Freeze the API", "- Update the docs", "Open questions") }
        showPage(fixture, editor, dark = dark)
        runOnIdle { editor.enterSelectMode(editor.blocks.subList(2, 5).map { it.id }) }
        capture(if (dark) "select-mode-dark" else "select-mode-light")
    }

    @Test
    fun selectModeLight() = runComposeUiTest { selectMode(dark = false) }

    @Test
    fun selectModeDark() = runComposeUiTest { selectMode(dark = true) }

    private fun ComposeUiTest.rangePicker(dark: Boolean) {
        val editor = fixture.open { listOf("Notes", "") }
        showPage(fixture, editor, dark = dark, width = 1100, height = 800)
        runOnIdle { editor.embedRequest = EmbedRequest(editor.blocks[1].id) }
        waitForIdle()
        capture(if (dark) "embed-search-dark" else "embed-search-light")
        onNodeWithText("Release notes").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        val source = fixture.sourceBlocks()
        onNodeWithText("Faster sync", substring = true).performClick()
        onNodeWithText("Dark mode for embeds", substring = true).performClick()
        capture(if (dark) "embed-range-picker-dark" else "embed-range-picker-light")
        source.size
    }

    private fun ComposeUiTest.bracket(dark: Boolean) {
        fixture.open { source -> listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 3)) }
        val sourceEditor = kotlinx.coroutines.runBlocking { fixture.editing.open(fixture.sourceId) }
        showPage(fixture, sourceEditor, dark = dark)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        Thread.sleep(500)
        capture(if (dark) "embedded-in-bracket-dark" else "embedded-in-bracket-light")
    }

    @Test
    fun bracketLight() = runComposeUiTest { bracket(dark = false) }

    @Test
    fun bracketDark() = runComposeUiTest { bracket(dark = true) }

    /** Edit in place (§5 A): the caret in the embed's second block, the label reads "Editing Release notes". */
    private fun ComposeUiTest.editInPlace(dark: Boolean) {
        var sourceBlocks: List<io.hiki.core.model.Block> = emptyList()
        val editor = fixture.open { source ->
            sourceBlocks = source
            listOf("Agenda for **Monday**", EmbedFixture.embedText(fixture.sourceId, source, 1, 3), "Questions from the team")
        }
        showPage(fixture, editor, dark = dark)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        onNode(androidx.compose.ui.test.hasTestTag(io.hiki.app.editor.embeddedBlockTag(sourceBlocks[2].id))).performClick()
        waitForIdle()
        Thread.sleep(300)
        capture(if (dark) "embed-edit-in-place-dark" else "embed-edit-in-place-light")
    }

    @Test
    fun editInPlaceLight() = runComposeUiTest { editInPlace(dark = false) }

    @Test
    fun editInPlaceDark() = runComposeUiTest { editInPlace(dark = true) }

    /** "Paste as" right below blocks pasted from Release notes (§1.3). */
    private fun ComposeUiTest.pasteAs(dark: Boolean) {
        var sourceBlocks: List<io.hiki.core.model.Block> = emptyList()
        val editor = fixture.open { source ->
            sourceBlocks = source
            listOf("Agenda for **Monday**", "", "Questions from the team")
        }
        val sourceEditor = kotlinx.coroutines.runBlocking { fixture.editing.open(fixture.sourceId) }
        val copied = sourceBlocks.subList(1, 4).map { it.id }
        val markdown = sourceEditor.blocksMarkdown(copied)
        sourceEditor.recordBlocksCopy(copied, markdown)
        showPage(fixture, editor, dark = dark)
        runOnIdle { editor.activate(editor.blocks[1].id, io.hiki.app.editor.CaretPlacement.AtOffset(0)) }
        waitForIdle()
        runOnIdle { editor.paste(markdown) }
        waitForIdle()
        capture(if (dark) "paste-as-menu-dark" else "paste-as-menu-light")
    }

    @Test
    fun pasteAsLight() = runComposeUiTest { pasteAs(dark = false) }

    @Test
    fun pasteAsDark() = runComposeUiTest { pasteAs(dark = true) }

    /** "Some embedded pages aren't published" (§6.3). */
    private fun publishDialog(dark: Boolean) = androidx.compose.ui.test.runDesktopComposeUiTest(width = 900, height = 640) {
        val backend = io.hiki.app.publish.StubPublishBackend(now = { 1_764_300_000_000L })
        backend.preflightOf = { scope ->
            io.hiki.app.publish.StubPublishBackend.defaultPreflight(scope).copy(
                unpublishedEmbeds = listOf(
                    io.hiki.app.publish.UnpublishedEmbedSource("p-notes", "Release notes", listOf("Team")),
                    io.hiki.app.publish.UnpublishedEmbedSource("p-roadmap", "Roadmap", listOf("Team", "Planning")),
                    io.hiki.app.publish.UnpublishedEmbedSource("p-hidden", null),
                ),
            )
        }
        val publish = io.hiki.app.sharing.SharePublishState(
            backend, "p-docs", "Weekly sync", io.hiki.app.sharing.RecordingShareHost(),
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined),
            now = { 1_764_300_000_000L }, slugCheckDelayMillis = 0,
        ).also { it.ensureLoaded() }
        publish.startForm()
        publish.publish()
        setContent {
            io.hiki.app.theme.HikiTheme(darkTheme = dark) {
                val colors = androidx.compose.material3.MaterialTheme.colorScheme
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().background(colors.surfaceContainerLow)) {
                    (publish.dialog as? io.hiki.app.sharing.PublishDialog.UnpublishedEmbeds)?.let { open -> io.hiki.app.sharing.UnpublishedEmbedsDialog(publish, open.sources) }
                }
            }
        }
        capture(if (dark) "publish-embeds-dialog-dark" else "publish-embeds-dialog-light")
    }

    @Test
    fun publishDialogLight() = publishDialog(dark = false)

    @Test
    fun publishDialogDark() = publishDialog(dark = true)

    @Test
    fun rangePickerLight() = runComposeUiTest { rangePicker(dark = false) }

    @Test
    fun rangePickerDark() = runComposeUiTest { rangePicker(dark = true) }
}
