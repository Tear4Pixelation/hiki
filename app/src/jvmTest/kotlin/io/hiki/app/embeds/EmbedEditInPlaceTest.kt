package io.hiki.app.embeds

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextRange
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.embeddedBlockTag
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.model.Block
import io.hiki.core.operations.Change
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Editing an embed's blocks in place (docs/embeds.md §5 A): the caret goes into the source's blocks, edits are the
 * source page's operations and undo steps, and the embed's edges hold (Enter stays inside, Backspace doesn't merge
 * across, arrows move between the host's blocks and the embed's).
 */
@OptIn(ExperimentalTestApi::class)
class EmbedEditInPlaceTest {
    private val fixture = EmbedFixture("embed-edit")

    @AfterTest
    fun cleanUp() = fixture.close()

    private lateinit var source: List<Block>

    /** Host "Before", an embed of source blocks 2–4 ("Faster sync…", "- Offline search", "- Dark mode…"), "After". */
    private fun ComposeUiTest.openHost(): PageEditorState {
        val host = fixture.open { blocks ->
            source = blocks
            listOf("Before", EmbedFixture.embedText(fixture.sourceId, blocks, 1, 3), "After")
        }
        showPage(fixture, host)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        return host
    }

    private fun sourceEditor(host: PageEditorState): PageEditorState = host.embeds!!.source(fixture.sourceId)!!.editor!!

    private fun ComposeUiTest.caretAtEnd(editor: PageEditorState) = runOnIdle {
        editor.blockField.edit { selection = TextRange(length) }
        editor.syncFromField()
    }

    private fun ComposeUiTest.caretAtStart(editor: PageEditorState) = runOnIdle {
        editor.blockField.edit { selection = TextRange(0) }
        editor.syncFromField()
    }

    private fun ComposeUiTest.press(key: Key) {
        onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(key) }
        waitForIdle()
    }

    @Test
    fun aClickPutsTheCaretIntoTheSourceAndTypingEditsTheSource() = runComposeUiTest {
        val host = openHost()
        val editor = sourceEditor(host)
        onNodeWithTag(embeddedBlockTag(source[2].id)).performClick()
        waitForIdle()
        assertEquals(source[2].id, runOnIdle { editor.activeBlockId })
        assertNull(runOnIdle { host.activeBlockId })
        onNodeWithText("Editing Release notes", substring = true).assertExists()
        onNode(isFocused() and hasSetTextAction()).performTextInput("!")
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks()[2].text.contains("!") }
        // The host page is untouched: only its embed block, whose text is the config.
        assertEquals(3, fixture.hostTexts().size)
        assertTrue(EmbedConfigCodec.isEmbedText(fixture.hostTexts()[1]))
        // Undo goes to the source's history while the caret is there.
        assertSame(editor, fixture.editing.historyTarget)
        runBlocking { editor.flush() }
        runOnIdle { runBlocking { editor.undo() } }
        waitUntil(timeoutMillis = 5_000) { !fixture.sourceBlocks()[2].text.contains("!") }
    }

    @Test
    fun enterAtTheEndOfTheLastBlockStaysInTheEmbed() = runComposeUiTest {
        val host = openHost()
        val editor = sourceEditor(host)
        onNodeWithTag(embeddedBlockTag(source[3].id)).performClick()
        waitForIdle()
        caretAtEnd(editor)
        press(Key.Enter)
        onNode(isFocused() and hasSetTextAction()).performTextInput("New item")
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks().any { it.text.contains("New item") } }
        val created = fixture.sourceBlocks().first { it.text.contains("New item") }
        val range = EmbedConfigCodec.parse(fixture.hostTexts()[1])!!.source.range
        assertTrue(range.contains(created), "the new block is inside the embed's range")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("New item", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals("Thanks to everyone", fixture.sourceBlocks().last().text)
    }

    @Test
    fun enterStaysInsideEvenWhenTheEndBoundsBlockIsGone() = runComposeUiTest {
        val host = openHost()
        // The block the end bound was taken from ("Thanks to everyone") is deleted: the bound is a key and holds.
        fixture.submit(listOf(Change.BlockDelete(source[4].id)))
        val editor = sourceEditor(host)
        waitUntil(timeoutMillis = 5_000) { runOnIdle { editor.blocks.none { it.id == source[4].id } } }
        onNodeWithTag(embeddedBlockTag(source[3].id)).performClick()
        waitForIdle()
        caretAtEnd(editor)
        press(Key.Enter)
        onNode(isFocused() and hasSetTextAction()).performTextInput("Still inside")
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks().any { it.text.contains("Still inside") } }
        val created = fixture.sourceBlocks().first { it.text.contains("Still inside") }
        assertTrue(EmbedConfigCodec.parse(fixture.hostTexts()[1])!!.source.range.contains(created))
    }

    @Test
    fun backspaceAtTheStartOfTheFirstBlockDoesNotMergeAcrossTheEdge() = runComposeUiTest {
        val host = openHost()
        val editor = sourceEditor(host)
        onNodeWithTag(embeddedBlockTag(source[1].id)).performClick()
        waitForIdle()
        caretAtStart(editor)
        press(Key.Backspace)
        Thread.sleep(300)
        assertEquals(fixture.sourceTexts, fixture.sourceBlocks().map { it.text })
        assertEquals(source[1].id, runOnIdle { editor.activeBlockId })
        // Delete at the end of the last block doesn't pull in the block after the embed either.
        onNodeWithTag(embeddedBlockTag(source[3].id)).performClick()
        waitForIdle()
        caretAtEnd(editor)
        press(Key.Delete)
        Thread.sleep(300)
        assertEquals(fixture.sourceTexts, fixture.sourceBlocks().map { it.text })
    }

    @Test
    fun arrowsMoveBetweenTheHostsBlocksAndTheEmbeds() = runComposeUiTest {
        val host = openHost()
        val editor = sourceEditor(host)
        val before = runOnIdle { host.blocks[0].id }
        val after = runOnIdle { host.blocks[2].id }
        runOnIdle { host.activate(before, CaretPlacement.AtOffset(0)) }
        waitForIdle()
        press(Key.DirectionDown)
        assertEquals(source[1].id, runOnIdle { editor.activeBlockId }, "↓ from the block above: the embed's first block")
        assertNull(runOnIdle { host.activeBlockId })
        press(Key.DirectionUp)
        assertEquals(before, runOnIdle { host.activeBlockId }, "↑ from the embed's first block: back to the host's block")
        assertNull(runOnIdle { editor.activeBlockId })
        runOnIdle { host.activate(after, CaretPlacement.AtOffset(0)) }
        waitForIdle()
        press(Key.DirectionUp)
        assertEquals(source[3].id, runOnIdle { editor.activeBlockId }, "↑ from the block below: the embed's last block")
        press(Key.DirectionDown)
        assertEquals(after, runOnIdle { host.activeBlockId }, "↓ from the embed's last block: the host's block after it")
        // Within the embed ↓ goes to the next embedded block, never to a source block outside the range.
        runOnIdle { host.activate(before, CaretPlacement.AtOffset(0)) }
        waitForIdle()
        press(Key.DirectionDown)
        press(Key.DirectionDown)
        assertEquals(source[2].id, runOnIdle { editor.activeBlockId })
    }

    @Test
    fun withoutEditOnTheSourceTheCardStaysReadOnly() = runComposeUiTest {
        fixture.onOpen = { editing -> editing.canEditPage = { pageId -> pageId != fixture.sourceId } }
        val host = openHost()
        val editor = sourceEditor(host)
        onNodeWithTag(embeddedBlockTag(source[2].id)).performClick()
        waitForIdle()
        assertTrue(runOnIdle { editor.readOnly })
        assertNull(runOnIdle { editor.activeBlockId })
        onNodeWithText("From Release notes").assertExists()
    }
}
