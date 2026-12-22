package io.hiki.app.embeds

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import io.hiki.app.editor.FLOATING_FORMATTING_BAR_TAG
import io.hiki.app.editor.INLINE_MENU_TAG
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.REMIND_POPOVER_TAG
import io.hiki.app.editor.embeddedBlockTag
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.model.Block
import io.hiki.core.operations.Change
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The editing tools inside an embed (docs/embeds.md §5 A, user decision 2026-12-04 "full editing tools inside an
 * embed"): the slash menu, the formatting bar, the link picker, the `[[` and date menus and selections across the
 * embed's blocks act on the source page's editor, are drawn at the embedded blocks, and never cross the embed's edge.
 */
@OptIn(ExperimentalTestApi::class)
class EmbedToolsUiTest {
    private val fixture = EmbedFixture("embed-tools")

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

    /** Clicks embedded block [index] of the source (the caret goes into the embed) and puts the caret at its end. */
    private fun ComposeUiTest.caretInto(host: PageEditorState, index: Int): PageEditorState {
        val editor = sourceEditor(host)
        onNodeWithTag(embeddedBlockTag(source[index].id)).performClick()
        waitForIdle()
        assertEquals(source[index].id, runOnIdle { editor.activeBlockId })
        runOnIdle {
            editor.blockField.edit { selection = TextRange(length) }
            editor.syncFromField()
        }
        waitForIdle()
        return editor
    }

    private fun ComposeUiTest.field(): SemanticsNodeInteraction = onNode(isFocused() and hasSetTextAction())

    private fun ComposeUiTest.press(key: Key, shift: Boolean = false, control: Boolean = false) {
        field().performKeyInput {
            when {
                shift -> withKeyDown(Key.ShiftLeft) { pressKey(key) }
                control -> withKeyDown(Key.CtrlLeft) { pressKey(key) }
                else -> pressKey(key)
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.boundsOf(tag: String): Rect = onNodeWithTag(tag).fetchSemanticsNode().boundsInWindow

    @Test
    fun theSlashMenuOpensAtTheEmbeddedBlockAndItsCommandGoesToTheSource() = runComposeUiTest {
        val host = openHost()
        val editor = caretInto(host, 2)
        field().performTextInput(" /head")
        waitForIdle()
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        assertNotNull(runOnIdle { editor.inlineMenu }, "the source's editor holds the menu")
        assertNull(runOnIdle { host.inlineMenu })
        // Under the embedded block's line, starting at its text (not at the host's caret, which has none).
        val block = boundsOf(embeddedBlockTag(source[2].id))
        val menu = boundsOf(INLINE_MENU_TAG)
        assertTrue(menu.top >= block.top && menu.top <= block.bottom + 48f, "menu $menu below block $block")
        assertTrue(menu.left >= block.left - 8f && menu.left <= block.right, "menu $menu starts in block $block")
        press(Key.Enter)
        onNodeWithTag(INLINE_MENU_TAG).assertDoesNotExist()
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks()[2].text.startsWith("# ") }
        assertEquals(3, fixture.hostTexts().size, "the host page is untouched")
    }

    @Test
    fun aSlashCommandThatCreatesABlockCreatesItInsideTheRange() = runComposeUiTest {
        val host = openHost()
        // The end bound's block is gone, so "after the last block" would be outside without the clamp.
        fixture.submit(listOf(Change.BlockDelete(source[4].id)))
        waitUntil(timeoutMillis = 5_000) { runOnIdle { sourceEditor(host).blocks.none { it.id == source[4].id } } }
        caretInto(host, 3)
        field().performTextInput(" /divider")
        waitForIdle()
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        press(Key.Enter)
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks().size > 4 }
        val range = EmbedConfigCodec.parse(fixture.hostTexts()[1])!!.source.range
        val created = fixture.sourceBlocks().filter { block -> source.none { it.id == block.id } }
        assertTrue(created.isNotEmpty())
        for (block in created) assertTrue(range.contains(block), "created block '${block.text}' is inside the embed")
    }

    @Test
    fun imagesAndDatabasesAreNotOfferedInsideAnEmbed() = runComposeUiTest {
        val host = openHost()
        val editor = caretInto(host, 2)
        field().performTextInput(" /")
        waitForIdle()
        val commands = runOnIdle { editor.inlineMenuEntries.mapNotNull { (it as? io.hiki.app.editor.InlineMenuEntry.AppCommand)?.command } }
        assertTrue(io.hiki.app.editor.AppSlashCommand.Image !in commands)
        assertTrue(io.hiki.app.editor.AppSlashCommand.Database !in commands)
        assertTrue(io.hiki.app.editor.AppSlashCommand.Embed in commands, "/embed is offered (cycles are refused by the picker)")
    }

    @Test
    fun embedInsideAnEmbedRefusesARangeThatWouldShowItself() = runComposeUiTest {
        val host = openHost()
        val editor = caretInto(host, 2)
        field().performTextInput(" /embed")
        waitForIdle()
        press(Key.Enter)
        assertNotNull(runOnIdle { editor.embedRequest }, "the source's editor asked for an embed")
        onNodeWithText("Embed blocks from", substring = true).assertExists()
        // The host page, whole: it holds the embed this caret is in.
        onNodeWithTag(io.hiki.app.editor.select.pagePickerRowTag(fixture.hostId)).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(androidx.compose.ui.test.hasTestTag(EMBED_WHOLE_PAGE_TAG)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(EMBED_WHOLE_PAGE_TAG).performClick()
        waitForIdle()
        onNodeWithTag(EMBED_CONFIRM_TAG).assertIsNotEnabled()
        // Release notes' own blocks with the `/embed` block among them: also refused (the existing rule).
        runOnIdle { editor.embedRequest = null }
        waitForIdle()
        assertEquals(3, fixture.hostTexts().size)
    }

    @Test
    fun embedInsideAnEmbedOfAnotherStretchIsAllowed() = runComposeUiTest {
        val host = openHost()
        val editor = caretInto(host, 2)
        field().performTextInput(" /embed")
        waitForIdle()
        press(Key.Enter)
        onNodeWithTag(io.hiki.app.editor.select.pagePickerRowTag(fixture.hostId)).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(androidx.compose.ui.test.hasTestTag(EMBED_CONFIRM_TAG)).fetchSemanticsNodes().isNotEmpty() }
        // Only "After" (not the embed block): no cycle.
        onNode(hasText("After") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag(EMBED_RANGE_PICKER_TAG))).performClick()
        waitForIdle()
        onNodeWithTag(EMBED_CONFIRM_TAG).assertIsEnabled().performClick()
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks().any { EmbedConfigCodec.isEmbedText(it.text) } }
        val written = fixture.sourceBlocks().first { EmbedConfigCodec.isEmbedText(it.text) }
        val range = EmbedConfigCodec.parse(fixture.hostTexts()[1])!!.source.range
        assertTrue(range.contains(written), "the nested embed is written inside the embedded range of the source")
        assertNull(runOnIdle { editor.embedRequest })
    }

    @Test
    fun theFormattingBarShowsAboveASelectionInTheEmbedAndFormatsTheSource() = runComposeUiTest {
        val host = openHost()
        val editor = caretInto(host, 2)
        // "- Offline search": select "Offline".
        runOnIdle {
            editor.blockField.edit { selection = TextRange(2, 9) }
            editor.syncFromField()
        }
        mainClock.advanceTimeBy(500)
        waitForIdle()
        val bar = boundsOf(FLOATING_FORMATTING_BAR_TAG)
        val block = boundsOf(embeddedBlockTag(source[2].id))
        assertTrue(bar.bottom <= block.top + 4f, "bar $bar above the selection in $block")
        assertTrue(bar.top >= block.top - 120f, "bar $bar near the embedded line $block")
        onNodeWithContentDescription("Bold", substring = true).performClick()
        waitForIdle()
        runOnIdle { runBlocking { editor.flush() } }
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks()[2].text == "- **Offline** search" }
        assertEquals(3, fixture.hostTexts().size)
    }

    @Test
    fun ctrlKOpensTheLinkPickerForTextSelectedInTheEmbed() = runComposeUiTest {
        val host = openHost()
        val editor = caretInto(host, 2)
        runOnIdle {
            editor.blockField.edit { selection = TextRange(2, 9) }
            editor.syncFromField()
        }
        waitForIdle()
        press(Key.K, control = true)
        assertTrue(runOnIdle { editor.isLinkPickerOpen }, "the source's editor opened the link picker")
        // The picker searches the selected text first ("Offline": no page); searching a page and picking it links the
        // source's text.
        onNodeWithText("No matching page").assertExists()
        onNode(hasSetTextAction() and hasText("Offline")).performTextReplacement("Weekly")
        waitForIdle()
        onNode(hasText("Weekly sync") and !androidx.compose.ui.test.hasTestTag("page-title")).performClick()
        waitForIdle()
        runOnIdle { runBlocking { editor.flush() } }
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks()[2].text.contains("hiki:page/${fixture.hostId.value}") }
    }

    @Test
    fun thePagePickerAndTheDateMenuWorkInsideAnEmbed() = runComposeUiTest {
        val host = openHost()
        val editor = caretInto(host, 2)
        field().performTextInput(" [[Week")
        waitForIdle()
        onNodeWithTag(INLINE_MENU_TAG).assertExists()
        press(Key.Enter)
        runOnIdle { runBlocking { editor.flush() } }
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks()[2].text.contains("hiki:page/${fixture.hostId.value}") }
        runOnIdle {
            editor.blockField.edit { selection = TextRange(length) }
            editor.syncFromField()
        }
        field().performTextInput(" /date")
        waitForIdle()
        press(Key.Enter)
        onNodeWithTag(REMIND_POPOVER_TAG).assertExists()
        assertNotNull(runOnIdle { editor.dateChipEdit }, "the source's editor holds the date popover")
    }

    @Test
    fun shiftArrowsSelectAcrossTheEmbedsBlocksButNotBeyondIt() = runComposeUiTest {
        val host = openHost()
        val editor = caretInto(host, 2)
        press(Key.DirectionDown, shift = true)
        val selection = assertNotNull(runOnIdle { editor.multiSelection }, "a selection across the embed's blocks")
        assertEquals(source[2].id, selection.anchor.blockId)
        assertEquals(source[3].id, selection.focus.blockId)
        // Past the last embedded block: the focus stays (never on "Thanks to everyone" or the host's "After").
        press(Key.DirectionDown, shift = true)
        assertEquals(source[3].id, runOnIdle { editor.multiSelection?.focus?.blockId })
        // To the end of "- Dark mode for embeds" and one more: still in the embed.
        repeat(7) { press(Key.DirectionRight, shift = true) }
        assertEquals(source[3].id, runOnIdle { editor.multiSelection?.focus?.blockId })
        assertEquals("- Dark mode for embeds".length, runOnIdle { editor.multiSelection?.focus?.offset })
        assertNull(runOnIdle { host.multiSelection })
        // The stand-in field holds the selected Markdown (what Ctrl+C copies).
        assertTrue(runOnIdle { editor.selectionField.text.toString() }.contains("Dark mode for embeds"))
        // Backspace deletes across the two blocks, on the source only.
        press(Key.Backspace)
        waitUntil(timeoutMillis = 5_000) { fixture.sourceBlocks().size == 4 }
        assertEquals(listOf("## Release 2.4", "Faster sync on **slow** networks", "- Offline search", "Thanks to everyone"), fixture.sourceBlocks().map { it.text })
        assertEquals(3, fixture.hostTexts().size)
    }

    @Test
    fun ctrlATwiceSelectsTheEmbedsBlocksOnly() = runComposeUiTest {
        val host = openHost()
        val editor = caretInto(host, 2)
        press(Key.A, control = true)
        press(Key.A, control = true)
        val selection = assertNotNull(runOnIdle { editor.multiSelection })
        assertEquals(source[1].id, selection.anchor.blockId)
        assertEquals(source[3].id, selection.focus.blockId)
        // Copy: the embed's three blocks, not the source's others.
        val copied = runOnIdle { editor.selectionField.text.toString() }
        assertTrue("Faster sync" in copied && "Dark mode" in copied && "Release 2.4" !in copied && "Thanks" !in copied, copied)
    }

    @Test
    fun aMouseDragSelectsAcrossTheEmbedsBlocks() = runComposeUiTest {
        val host = openHost()
        val editor = sourceEditor(host)
        val first = boundsOf(embeddedBlockTag(source[1].id))
        val last = boundsOf(embeddedBlockTag(source[3].id))
        onRoot().performMouseInput {
            moveTo(Offset(first.left + 4f, first.center.y))
            press()
            moveTo(Offset(first.left + 40f, first.center.y + 10f))
            moveTo(Offset(last.left + 60f, last.center.y))
            release()
        }
        waitForIdle()
        val selection = assertNotNull(runOnIdle { editor.multiSelection })
        assertEquals(source[1].id, selection.anchor.blockId)
        assertEquals(source[3].id, selection.focus.blockId)
        assertNull(runOnIdle { host.multiSelection })
    }
}
