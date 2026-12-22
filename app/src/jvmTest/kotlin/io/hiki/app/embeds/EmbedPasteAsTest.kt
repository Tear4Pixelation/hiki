package io.hiki.app.embeds

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.PASTE_AS_EMBED_TAG
import io.hiki.app.editor.PASTE_AS_MENU_TAG
import io.hiki.app.editor.PageEditorState
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.model.Block
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** "Paste as" after pasting copied blocks (docs/embeds.md §1.3): Text (default) or Embed of the copied range. */
@OptIn(ExperimentalTestApi::class)
class EmbedPasteAsTest {
    private val fixture = EmbedFixture("embed-paste")

    @AfterTest
    fun cleanUp() = fixture.close()

    private lateinit var source: List<Block>

    /** The host page ("Notes", an empty block with the caret) and source blocks 2–4 copied in select mode. */
    private fun ComposeUiTest.copyAndOpen(show: Boolean = true): Pair<PageEditorState, String> {
        val host = fixture.open { blocks ->
            source = blocks
            listOf("Notes", "")
        }
        val sourceEditor = runBlocking { fixture.editing.open(fixture.sourceId) }
        val copied = source.subList(1, 4).map { it.id }
        val markdown = sourceEditor.blocksMarkdown(copied)
        sourceEditor.recordBlocksCopy(copied, markdown)
        if (show) showPage(fixture, host)
        runOnIdle { host.activate(host.blocks[1].id, CaretPlacement.AtOffset(0)) }
        waitForIdle()
        return host to markdown
    }

    @Test
    fun embedReplacesThePastedCopyWithAnEmbedOfTheRange() = runComposeUiTest {
        val (host, markdown) = copyAndOpen()
        runOnIdle { host.paste(markdown) }
        waitForIdle()
        assertNotNull(runOnIdle { host.pasteAsOffer })
        onNodeWithTag(PASTE_AS_MENU_TAG).assertExists()
        assertEquals(listOf("Notes") + fixture.sourceTexts.subList(1, 4), fixture.hostTexts())
        onNodeWithTag(PASTE_AS_EMBED_TAG).performClick()
        waitUntil(timeoutMillis = 5_000) { fixture.hostTexts().size == 2 && EmbedConfigCodec.isEmbedText(fixture.hostTexts()[1]) }
        val config = EmbedConfigCodec.parse(fixture.hostTexts()[1])!!
        assertEquals(fixture.sourceId, config.source.pageId)
        assertEquals(EmbedFixture.embedText(fixture.sourceId, source, 1, 3), fixture.hostTexts()[1])
        assertTrue(onAllNodes(hasTestTag(PASTE_AS_MENU_TAG)).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun enterEscAndTypingKeepTheText() = runComposeUiTest {
        val (host, markdown) = copyAndOpen()
        runOnIdle { host.paste(markdown) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertNull(runOnIdle { host.pasteAsOffer })
        assertEquals(listOf("Notes") + fixture.sourceTexts.subList(1, 4), fixture.hostTexts())
        // Enter on the default (Text) keeps the text too, and doesn't split the block.
        runOnIdle { host.activate(host.blocks.last().id, CaretPlacement.AtOffset(host.blocks.last().text.length)) }
        runOnIdle { host.paste("\n\n" + markdown) }
        waitForIdle()
        assertNotNull(runOnIdle { host.pasteAsOffer })
        val countWithMenu = runOnIdle { host.blocks.size }
        onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertNull(runOnIdle { host.pasteAsOffer })
        assertEquals(countWithMenu, runOnIdle { host.blocks.size })
        // Typing closes it.
        runOnIdle { host.paste("\n\n" + markdown) }
        waitForIdle()
        assertNotNull(runOnIdle { host.pasteAsOffer })
        onNode(isFocused() and hasSetTextAction()).performTextInput("x")
        waitForIdle()
        assertNull(runOnIdle { host.pasteAsOffer })
    }

    @Test
    fun otherTextTheSamePageOrAnOlderServerPasteWithoutTheMenu() = runComposeUiTest {
        val (host, _) = copyAndOpen(show = false)
        runOnIdle { host.paste("One\n\nTwo") }
        assertNull(runOnIdle { host.pasteAsOffer }, "text that wasn't copied from blocks")
        // Blocks of the host page itself pasted on it: a copy only.
        host.recordBlocksCopy(listOf(host.blocks[0].id), "Notes")
        runOnIdle { host.activate(host.blocks.last().id, CaretPlacement.AtOffset(host.blocks.last().text.length)) }
        runOnIdle { host.paste("\n\nNotes") }
        assertNull(runOnIdle { host.pasteAsOffer }, "the page's own blocks")
        // A server without the embeds feature.
        fixture.editing.serverFeatures = emptySet()
        val sourceEditor = runBlocking { fixture.editing.open(fixture.sourceId) }
        val copied = source.subList(1, 4).map { it.id }
        val markdown = sourceEditor.blocksMarkdown(copied)
        sourceEditor.recordBlocksCopy(copied, markdown)
        runOnIdle { host.paste("\n\n" + markdown) }
        assertNull(runOnIdle { host.pasteAsOffer })
    }

    @Test
    fun oneCopiedBlockPastedIntoAnEmptyBlockOffersEmbedToo() = runComposeUiTest {
        val host = fixture.open { blocks ->
            source = blocks
            listOf("Notes", "")
        }
        val sourceEditor = runBlocking { fixture.editing.open(fixture.sourceId) }
        sourceEditor.recordBlocksCopy(listOf(source[1].id), sourceEditor.blocksMarkdown(listOf(source[1].id)))
        showPage(fixture, host)
        runOnIdle { host.activate(host.blocks[1].id, CaretPlacement.AtOffset(0)) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).performTextInput(fixture.sourceTexts[1])
        waitForIdle()
        assertNotNull(runOnIdle { host.pasteAsOffer })
        onNodeWithTag(PASTE_AS_EMBED_TAG).performClick()
        waitUntil(timeoutMillis = 5_000) { fixture.hostTexts().lastOrNull()?.let(EmbedConfigCodec::isEmbedText) == true }
        assertEquals(EmbedFixture.embedText(fixture.sourceId, source, 1, 1), fixture.hostTexts().last())
    }
}
