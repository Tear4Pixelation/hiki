package io.hiki.app.embeds

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.editor.BLOCK_HANDLE_TAG
import io.hiki.app.editor.EMBEDDED_IN_BRACKET_TAG
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * "Embedded in" in the block's ⋮ menu (docs/embeds.md §13, decided 2026-12-04), light and dark, into
 * build/embedded-in-menu-screenshots/: the menu of a block in the embedded stretch with the pages' submenu open.
 */
@OptIn(ExperimentalTestApi::class)
class EmbeddedInMenuScreenshotTest {
    private val fixture = EmbedFixture("embedded-in-menu-shots")
    private val outputDirectory = File("build/embedded-in-menu-screenshots").apply { mkdirs() }

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun ComposeUiTest.capture(name: String) {
        waitForIdle()
        Thread.sleep(300)
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(outputDirectory, "$name.png"))
    }

    private fun ComposeUiTest.handleMenu(dark: Boolean) {
        fixture.open { source -> listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 3)) }
        val sourceEditor = kotlinx.coroutines.runBlocking { fixture.editing.open(fixture.sourceId) }
        showPage(fixture, sourceEditor, dark = dark)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(EMBEDDED_IN_BRACKET_TAG)).fetchSemanticsNodes().isNotEmpty() }
        // The ⋮ handle of block 2 ("- Offline search"), inside the embedded stretch 1–3.
        val handles = onAllNodes(hasTestTag(BLOCK_HANDLE_TAG), useUnmergedTree = true)
        val byTop = handles.fetchSemanticsNodes().indices.sortedBy { position -> handles[position].getBoundsInRoot().top.value }
        handles[byTop[2]].performClick()
        waitUntil(timeoutMillis = 3_000) { onAllNodes(hasText("Embedded in 1 page")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Embedded in 1 page").performClick()
        waitUntil(timeoutMillis = 3_000) { onAllNodes(hasText("Weekly sync")).fetchSemanticsNodes().isNotEmpty() }
        capture("handle-menu-submenu-${if (dark) "dark" else "light"}")
    }

    @Test
    fun handleMenuLight() = runComposeUiTest { handleMenu(dark = false) }

    @Test
    fun handleMenuDark() = runComposeUiTest { handleMenu(dark = true) }
}
