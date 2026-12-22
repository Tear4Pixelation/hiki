package io.hiki.app.embeds

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.EMBEDDED_IN_BRACKET_TAG
import io.hiki.app.editor.EmbedRequest
import io.hiki.app.editor.select.pagePickerRowTag
import io.hiki.app.editor.selectRowTag
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test

/**
 * Embeds review round 1, light and dark, into build/embeds-review1-screenshots/: the page search menu at the caret,
 * the range picker (no title, the keyboard hint), the card's header segment, the "Embedded in" bracket at rest,
 * and hovered, and Embed elsewhere…'s picker above the select toolbar.
 */
@OptIn(ExperimentalTestApi::class)
class EmbedReview1ScreenshotTest {
    private val fixture = EmbedFixture("embed-review1-shots")
    private val outputDirectory = File("build/embeds-review1-screenshots").apply { mkdirs() }

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun ComposeUiTest.capture(name: String) {
        waitForIdle()
        Thread.sleep(300)
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(outputDirectory, "$name.png"))
    }

    private fun suffix(dark: Boolean) = if (dark) "dark" else "light"

    private fun ComposeUiTest.searchAndRange(dark: Boolean) {
        val editor = fixture.open { listOf("Agenda for **Monday**", "Questions from the team", "") }
        showPage(fixture, editor, dark = dark, width = 1100, height = 800)
        runOnIdle { editor.embedRequest = EmbedRequest(editor.blocks[2].id) }
        capture("page-search-menu-${suffix(dark)}")
        onNodeWithTag(pagePickerRowTag(fixture.sourceId)).performClick()
        val source = fixture.sourceBlocks()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(selectRowTag(source[1].id))).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(selectRowTag(source[1].id)).performClick()
        onNodeWithTag(selectRowTag(source[3].id)).performClick()
        onNodeWithTag(EMBED_RANGE_PICKER_TAG).performKeyInput { pressKey(Key.DirectionDown) }
        capture("range-picker-${suffix(dark)}")
    }

    @Test
    fun searchAndRangeLight() = runComposeUiTest { searchAndRange(dark = false) }

    @Test
    fun searchAndRangeDark() = runComposeUiTest { searchAndRange(dark = true) }

    private fun ComposeUiTest.card(dark: Boolean) {
        val editor = fixture.open { source -> listOf("Agenda for **Monday**", EmbedFixture.embedText(fixture.sourceId, source, 0, 3), "Questions from the team") }
        showPage(fixture, editor, dark = dark)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        capture("card-${suffix(dark)}")
        // Hovered: the actions at the header's end.
        onNodeWithTag(EMBED_CARD_BODY_TAG).performMouseInput { moveTo(center) }
        capture("card-hovered-${suffix(dark)}")
    }

    @Test
    fun cardLight() = runComposeUiTest { card(dark = false) }

    @Test
    fun cardDark() = runComposeUiTest { card(dark = true) }

    private fun ComposeUiTest.bracket(dark: Boolean) {
        fixture.open { source -> listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 3)) }
        val sourceEditor = kotlinx.coroutines.runBlocking { fixture.editing.open(fixture.sourceId) }
        showPage(fixture, sourceEditor, dark = dark)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(EMBEDDED_IN_BRACKET_TAG)).fetchSemanticsNodes().isNotEmpty() }
        capture("bracket-${suffix(dark)}")
        val target = onAllNodes(hasTestTag(EMBEDDED_IN_BRACKET_TAG)).onFirst()
        target.performMouseInput { moveTo(Offset(6.dp.toPx(), height / 2f)) }
        capture("bracket-hovered-${suffix(dark)}")
        // No menu from the bracket since 2026-12-04: the block menus list the pages (EmbeddedInMenuScreenshotTest).
    }

    @Test
    fun bracketLight() = runComposeUiTest { bracket(dark = false) }

    @Test
    fun bracketDark() = runComposeUiTest { bracket(dark = true) }

    private fun ComposeUiTest.embedElsewhere(dark: Boolean) {
        val editor = fixture.open { listOf("Agenda for **Monday**", "## Decisions", "Ship the *beta* on Friday", "- Freeze the API", "Open questions") }
        showPage(fixture, editor, dark = dark)
        runOnIdle { editor.enterSelectMode(editor.blocks.subList(2, 4).map { it.id }) }
        waitForIdle()
        onNodeWithTag("select-embed-elsewhere").performClick()
        capture("embed-elsewhere-picker-${suffix(dark)}")
    }

    @Test
    fun embedElsewhereLight() = runComposeUiTest { embedElsewhere(dark = false) }

    @Test
    fun embedElsewhereDark() = runComposeUiTest { embedElsewhere(dark = true) }
}
