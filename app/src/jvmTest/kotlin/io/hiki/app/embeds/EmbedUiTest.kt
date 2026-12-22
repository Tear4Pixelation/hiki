package io.hiki.app.embeds

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.editor.EmbedRequest
import io.hiki.app.editor.selectRowTag
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Embed blocks on a page (docs/embeds.md §1, §3): the card, live updates, the states, the pickers, Convert to copy. */
@OptIn(ExperimentalTestApi::class)
class EmbedUiTest {
    private val fixture = EmbedFixture("embed-ui")

    @AfterTest
    fun cleanUp() = fixture.close()

    @Test
    fun theCardShowsTheRangeAndFollowsTheSource() = runComposeUiTest {
        val editor = fixture.open { source -> listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 3), "After") }
        showPage(fixture, editor)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("From Release notes", substring = true).assertExists()
        onNodeWithText("Faster sync on slow networks", substring = true).assertExists()
        onNodeWithText("Dark mode for embeds", substring = true).assertExists()
        // Outside the range: the heading before it, the line after it.
        assertTrue(onAllNodes(hasText("Release 2.4", substring = true)).fetchSemanticsNodes().isEmpty())
        assertTrue(onAllNodes(hasText("Thanks to everyone", substring = true)).fetchSemanticsNodes().isEmpty())
        // A block inserted between the ends appears; one inserted right before the first stays out (§2.2).
        val blocks = fixture.sourceBlocks()
        fixture.submit(
            listOf(
                Change.BlockCreate(BlockId.generate(), fixture.sourceId, FractionalIndex.between(blocks[1].position, blocks[2].position), "Inserted inside"),
                Change.BlockCreate(BlockId.generate(), fixture.sourceId, FractionalIndex.between(blocks[0].position, blocks[1].position), "Inserted before"),
            ),
        )
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Inserted inside", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(onAllNodes(hasText("Inserted before", substring = true)).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun aSourceTheViewerCantSeeShowsNeitherTitleNorCount() = runComposeUiTest {
        val hidden = PageId.generate()
        val editor = fixture.open { listOf("Notes", EmbedFixture.wholePageText(hidden)) }
        showPage(fixture, editor)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("You can't see this content")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Embedded content").assertExists()
        assertTrue(onAllNodes(hasText("From", substring = true)).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun aSourceInTheTrashSaysSo() = runComposeUiTest {
        val editor = fixture.open { listOf(EmbedFixture.wholePageText(fixture.sourceId)) }
        showPage(fixture, editor)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        fixture.submit(listOf(Change.PageDelete(fixture.sourceId)))
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("The source page is in the trash")).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun slashEmbedPicksAPageThenARange() = runComposeUiTest {
        val editor = fixture.open { listOf("Notes", "") }
        showPage(fixture, editor)
        val target = runOnIdle { editor.blocks[1].id }
        runOnIdle { editor.embedRequest = EmbedRequest(target) }
        waitForIdle()
        onNodeWithText("Release notes").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Embed from Release notes")).fetchSemanticsNodes().isNotEmpty() }
        val source = fixture.sourceBlocks()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(androidx.compose.ui.test.hasTestTag(selectRowTag(source[1].id))).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(selectRowTag(source[1].id)).performClick()
        onNodeWithTag(selectRowTag(source[3].id)).performClick()
        waitForIdle()
        onNodeWithText("Blocks 2–4 · 3 blocks").assertExists()
        onNodeWithTag(EMBED_CONFIRM_TAG).performClick()
        waitForIdle()
        val written = fixture.hostTexts()
        assertEquals(listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 3)), written)
        assertEquals(null, runOnIdle { editor.embedRequest })
    }

    @Test
    fun wholePageAndConvertToCopy() = runComposeUiTest {
        val editor = fixture.open { listOf(EmbedFixture.wholePageText(fixture.sourceId)) }
        showPage(fixture, editor)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Thanks to everyone", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        val config = EmbedConfigCodec.parse(runOnIdle { editor.blocks[0].text })
        assertIs<EmbedSource.WholePage>(config?.source)
        runOnIdle { editor.convertEmbedToCopy(editor.blocks[0].id, fixture.sourceTexts) }
        assertEquals(fixture.sourceTexts, fixture.hostTexts())
        // The source is untouched.
        assertEquals(fixture.sourceTexts, fixture.sourceBlocks().map { it.text })
    }

    @Test
    fun theSourceShowsWhereItIsEmbedded() = runComposeUiTest {
        fixture.open { source -> listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 3)) }
        val sourceEditor = kotlinx.coroutines.runBlocking { fixture.editing.open(fixture.sourceId) }
        val brackets = kotlinx.coroutines.runBlocking { sourceEditor.embeddedInBrackets() }
        val blocks = fixture.sourceBlocks()
        assertEquals(1, brackets.size)
        assertEquals(blocks[1].id, brackets.single().firstBlockId)
        assertEquals(blocks[3].id, brackets.single().lastBlockId)
        assertEquals(listOf(fixture.hostId), brackets.single().hostPageIds)
        showPage(fixture, sourceEditor)
        // The bracket itself is drawn (EmbedScreenshotTest.bracket*); its tooltip anchor has no semantics of its own.
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun embedElsewhereAppendsAnEmbedOfTheSelection() = runComposeUiTest {
        val editor = fixture.open { listOf("One", "Two", "Three") }
        showPage(fixture, editor)
        val chosen = runOnIdle { editor.blocks.subList(1, 3).map { it.id } }
        val result = kotlinx.coroutines.runBlocking { editor.appendEmbedTo(chosen, fixture.sourceId)?.await() }
        assertTrue(result != null)
        val sourceTexts = fixture.sourceBlocks().map { it.text }
        assertEquals(fixture.sourceTexts.size + 1, sourceTexts.size)
        val embedded = EmbedConfigCodec.parse(sourceTexts.last())
        assertEquals(fixture.hostId, embedded?.source?.pageId)
        // A gap can't be embedded.
        assertEquals(null, runOnIdle { editor.embedTextOf(listOf(editor.blocks[0].id, editor.blocks[2].id)) })
    }
}
