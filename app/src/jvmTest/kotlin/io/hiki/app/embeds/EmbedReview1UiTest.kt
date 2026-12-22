package io.hiki.app.embeds

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.EmbedRequest
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.embeddedBlockTag
import io.hiki.app.editor.select.PAGE_PICKER_FIELD_TAG
import io.hiki.app.editor.select.PAGE_PICKER_MENU_TAG
import io.hiki.app.editor.select.pagePickerRowTag
import io.hiki.app.editor.selectRowTag
import io.hiki.core.model.Block
import io.hiki.core.model.PageId
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Embeds review round 1: the page search as a menu at the caret, Enter embeds in the range picker, the page title isn't
 * offered there, the card's header segment with its actions at the end, Edit range in each case that failed or could
 * fail ("Embedded in": EmbeddedInMenuUiTest).
 */
@OptIn(ExperimentalTestApi::class)
class EmbedReview1UiTest {
    private val fixture = EmbedFixture("embed-review1")

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun ComposeUiTest.openSearch(): PageEditorState {
        val editor = fixture.open { listOf("Notes", "") }
        showPage(fixture, editor)
        val target = runOnIdle { editor.blocks[1].id }
        runOnIdle { editor.embedRequest = EmbedRequest(target) }
        waitForIdle()
        return editor
    }

    private fun ComposeUiTest.pickSource() {
        onNodeWithTag(pagePickerRowTag(fixture.sourceId)).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(EMBED_RANGE_PICKER_TAG)).fetchSemanticsNodes().isNotEmpty() }
        val source = fixture.sourceBlocks()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(selectRowTag(source[1].id))).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.pressInPicker(key: Key) {
        onNodeWithTag(EMBED_RANGE_PICKER_TAG).performKeyInput { pressKey(key) }
        waitForIdle()
    }

    @Test
    fun thePageSearchIsAMenuAtTheCaretDrivenByTheKeyboard() = runComposeUiTest {
        openSearch()
        onNodeWithTag(PAGE_PICKER_MENU_TAG).assertExists()
        onNodeWithTag(PAGE_PICKER_FIELD_TAG).assertIsFocused()
        // Not a dialog any more.
        assertTrue(onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())
        // Below the caret's line: the menu starts under "Notes" (the line before the `/embed` block).
        val notesBottom = onNodeWithText("Notes").getBoundsInRoot().bottom
        assertTrue(onNodeWithTag(PAGE_PICKER_MENU_TAG).getBoundsInRoot().top >= notesBottom, "the menu opens at the caret, below the line above it")
        // Typing filters; ↓ / ↑ move the highlight; Enter picks the highlighted page and opens the range step.
        onNodeWithTag(PAGE_PICKER_FIELD_TAG).performTextInput("release")
        waitForIdle()
        assertTrue(onAllNodes(hasTestTag(pagePickerRowTag(fixture.hostId))).fetchSemanticsNodes().isEmpty())
        onNodeWithTag(PAGE_PICKER_FIELD_TAG).performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionUp)
            pressKey(Key.Enter)
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Embed from Release notes")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(onAllNodes(hasTestTag(PAGE_PICKER_MENU_TAG)).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun escapeClosesTheSearch() = runComposeUiTest {
        val editor = openSearch()
        onNodeWithTag(PAGE_PICKER_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertNull(runOnIdle { editor.embedRequest })
    }

    @Test
    fun enterEmbedsThePickedRange() = runComposeUiTest {
        openSearch()
        pickSource()
        val source = fixture.sourceBlocks()
        onNodeWithTag(selectRowTag(source[1].id)).performClick()
        onNodeWithTag(selectRowTag(source[3].id)).performClick()
        waitForIdle()
        pressInPicker(Key.Enter)
        assertEquals(listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 3)), fixture.hostTexts())
    }

    @Test
    fun enterWithNothingPickedEmbedsTheFocusedBlock() = runComposeUiTest {
        openSearch()
        pickSource()
        val source = fixture.sourceBlocks()
        pressInPicker(Key.DirectionDown)
        pressInPicker(Key.DirectionDown)
        pressInPicker(Key.Enter)
        assertEquals(listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 1)), fixture.hostTexts())
    }

    @Test
    fun enterWithNothingFocusedDoesNothing() = runComposeUiTest {
        val editor = openSearch()
        pickSource()
        pressInPicker(Key.Enter)
        onNodeWithTag(EMBED_RANGE_PICKER_TAG).assertExists()
        assertNotNull(runOnIdle { editor.embedRequest })
        assertEquals(listOf("Notes", ""), fixture.hostTexts())
    }

    @Test
    fun theRangePickerShowsNoTitleAndTheKeyboardHint() = runComposeUiTest {
        openSearch()
        pickSource()
        // The title is only the header's "Embed from Release notes": no title field to pick.
        val titleNodes = onAllNodes(hasText("Release notes") and hasAnyAncestor(hasTestTag(EMBED_RANGE_PICKER_TAG))).fetchSemanticsNodes()
        assertTrue(titleNodes.isEmpty(), "the page title isn't shown as a row")
        onNodeWithText("Embed from Release notes").assertExists()
        onNodeWithTag(EMBED_RANGE_HINT_TAG).assertExists()
        onNodeWithText(EMBED_RANGE_HINT).assertExists()
    }

    @Test
    fun theCardHeaderIsASegmentWithItsActionsAtTheEnd() = runComposeUiTest {
        val editor = fixture.open { source -> listOf("Notes", EmbedFixture.embedText(fixture.sourceId, source, 1, 3)) }
        showPage(fixture, editor)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        val header = onNodeWithTag(EMBED_CARD_HEADER_TAG).getBoundsInRoot()
        val actions = onNodeWithTag(EMBED_CARD_ACTIONS_TAG).getBoundsInRoot()
        val body = onNodeWithTag(EMBED_CARD_BODY_TAG).getBoundsInRoot()
        assertTrue(header.right - actions.right <= 4.dp + 0.5.dp, "the actions end at the header's end (${header.right} vs ${actions.right})")
        assertTrue(actions.left > header.left + (header.right - header.left) / 2, "the actions are in the header's end half")
        assertTrue(body.top - header.bottom >= 1.5.dp, "the header is a segment of its own (${header.bottom} → ${body.top})")
    }

    /** Host "Before", an embed of source blocks 2–4, "After". */
    private fun ComposeUiTest.openHost(texts: (List<Block>) -> List<String> = { blocks -> listOf("Before", EmbedFixture.embedText(fixture.sourceId, blocks, 1, 3), "After") }): PageEditorState {
        val host = fixture.open(texts)
        showPage(fixture, host)
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Offline search", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        return host
    }

    @Test
    fun editRangeWorksWhileTheCaretIsInTheEmbed() = runComposeUiTest {
        val host = openHost()
        val source = fixture.sourceBlocks()
        // The caret goes into the embed ("Editing Release notes"): the tools are the source's editor's then.
        onNodeWithTag(embeddedBlockTag(source[2].id)).performClick()
        waitForIdle()
        assertNotNull(runOnIdle { host.embeds?.editingIn }, "the caret is in the embed")
        onNodeWithTag("embed-edit-range").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(EMBED_RANGE_PICKER_TAG)).fetchSemanticsNodes().isNotEmpty() }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Blocks 2–4 · 3 blocks")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(selectRowTag(source[4].id)).performClick()
        waitForIdle()
        pressInPicker(Key.Enter)
        assertEquals(listOf("Before", EmbedFixture.embedText(fixture.sourceId, source, 1, 4), "After"), fixture.hostTexts())
        assertNull(runOnIdle { host.embedRequest })
    }

    @Test
    fun editRangeOfAWholePageEmbedOpensWithWholePageOn() = runComposeUiTest {
        val host = openHost { listOf("Before", EmbedFixture.wholePageText(fixture.sourceId)) }
        onNodeWithTag("embed-edit-range").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(EMBED_WHOLE_PAGE_TAG)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(EMBED_WHOLE_PAGE_TAG).assertIsOn()
        pressInPicker(Key.Enter)
        assertEquals(listOf("Before", EmbedFixture.wholePageText(fixture.sourceId)), fixture.hostTexts())
        assertNull(runOnIdle { host.embedRequest })
    }

    @Test
    fun editRangeAfterTheRangeEndsWereDeleted() = runComposeUiTest {
        val host = openHost()
        val source = fixture.sourceBlocks()
        fixture.submit((1..3).map { index -> io.hiki.core.operations.Change.BlockDelete(source[index].id) })
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("The embedded blocks were deleted")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Edit range").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(EMBED_RANGE_PICKER_TAG)).fetchSemanticsNodes().isNotEmpty() }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(selectRowTag(source[4].id))).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(selectRowTag(source[4].id)).performClick()
        waitForIdle()
        pressInPicker(Key.Enter)
        val remaining = fixture.sourceBlocks()
        assertEquals(listOf("Before", EmbedFixture.embedText(fixture.sourceId, remaining, 1, 1), "After"), fixture.hostTexts())
        assertNull(runOnIdle { host.embedRequest })
    }
    // The "Embedded in" bracket stopped being clickable on 2026-12-04: EmbeddedInMenuUiTest covers it and the menu entry.
}
