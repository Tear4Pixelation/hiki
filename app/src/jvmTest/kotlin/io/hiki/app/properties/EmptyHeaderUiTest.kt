package io.hiki.app.properties

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PAGE_TITLE_TAG
import io.hiki.app.editor.PageEditor
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The empty page header (ui-properties.md "Empty header", decided 2026-11-17) in the real page editor over a SQLite
 * store: a page without tags, types or properties takes only the chips' gap under the title, the chips overlay it on
 * hover or title focus without moving anything, Tab reaches them, and a page with types and tags keeps its layout.
 */
@OptIn(ExperimentalTestApi::class)
class EmptyHeaderUiTest {
    private fun open(content: PropertiesFixture.Content): PropertiesFixture = PropertiesFixture(
        content = content,
        extraChanges = { fixture ->
            listOf(Change.BlockCreate(BlockId.generate(), fixture.pageId, FractionalIndex.between(null, null), FIRST_BLOCK))
        },
    ).open()

    /** The store closes only after the composition is gone (the title's blur writes when it is disposed). */
    private fun withPage(content: PropertiesFixture.Content, block: ComposeUiTest.(PropertiesFixture) -> Unit) {
        val fixture = open(content)
        try {
            runComposeUiTest { block(fixture) }
        } finally {
            fixture.close()
        }
    }

    private fun ComposeUiTest.show(fixture: PropertiesFixture, width: Dp = 760.dp) {
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    PageEditor(
                        editor = fixture.editor,
                        pageTitle = { "The Hobbit" },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(16.dp),
                        linkablePages = emptyList(),
                        storedTitle = "The Hobbit",
                        modifier = Modifier.size(width, 700.dp),
                        header = { Text("Breadcrumbs") },
                    )
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.bounds(tag: String): DpRect = onNodeWithTag(tag, useUnmergedTree = true).getBoundsInRoot()
    private fun ComposeUiTest.title(): DpRect = bounds(PAGE_TITLE_TAG)
    /** The first block's text (its line box, inside the block's own 3 dp padding). */
    private fun ComposeUiTest.firstBlock(): DpRect = onNodeWithText(FIRST_BLOCK).getBoundsInRoot()

    private fun ComposeUiTest.firstLineTop(): Dp = firstBlock().top

    private fun ComposeUiTest.assertChipsClearTheText() {
        val chips = bounds(PropertiesTestTags.EMPTY_CHIPS)
        assertTrue(chips.top >= title().bottom, "the chips start under the title's line box (${chips.top} vs ${title().bottom})")
        assertTrue(chips.bottom <= firstLineTop(), "the chips end above the first line (${chips.bottom} vs ${firstLineTop()})")
        assertEquals(PropertiesMetrics.ChipHeight, chips.bottom - chips.top)
    }

    @Test
    fun anEmptyPageTakesOnlyTheChipsGapAndHoverMovesNothing() = withPage(PropertiesFixture.Content.Bare) { fixture ->
        show(fixture)
        onNodeWithTag(PropertiesTestTags.CHIPS_AND_CONTAINER).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.TAGS_LINE).assertDoesNotExist()
        // Title line box → first block: 2 dp + the 32 dp chips; its first line 3 dp further (the block's padding).
        assertEquals(PropertiesMetrics.TitleBottom + PropertiesMetrics.EmptyHeaderGap + BlockPadding, firstLineTop() - title().bottom)
        assertEquals(37.dp, firstLineTop() - title().bottom)
        // At rest the chips are hidden: not clickable, not focusable.
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertIsNotEnabled()
        val blockAtRest = firstBlock()
        val titleAtRest = title()

        onNodeWithTag(PAGE_TITLE_TAG).performMouseInput { moveTo(center) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertIsEnabled()
        onNodeWithTag(PropertiesTestTags.EMPTY_ADD_PROPERTY).assertIsEnabled()
        onNodeWithTag(PropertiesTestTags.ADD_TAGS).assertIsEnabled()
        // Zero layout shift.
        assertEquals(blockAtRest, firstBlock())
        assertEquals(titleAtRest, title())
        assertChipsClearTheText()
        // The three chips on one line.
        val addType = bounds(PropertiesTestTags.ADD_TYPE)
        assertEquals(addType.top, bounds(PropertiesTestTags.EMPTY_ADD_PROPERTY).top)
        assertEquals(addType.top, bounds(PropertiesTestTags.ADD_TAGS).top)

        // Leaving the header hides them again.
        onNodeWithTag(PAGE_TITLE_TAG).performMouseInput { moveTo(androidx.compose.ui.geometry.Offset(center.x, 2000f)) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertIsNotEnabled()
        assertEquals(blockAtRest, firstBlock())
    }

    @Test
    fun titleFocusShowsTheChipsAndTabReachesThem() = withPage(PropertiesFixture.Content.Bare) { fixture ->
        show(fixture)
        val blockAtRest = firstBlock()
        runOnIdle { fixture.editor.focusTarget!!.focusTitle() }
        waitForIdle()
        onNodeWithTag(PAGE_TITLE_TAG).assertIsFocused()
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertIsEnabled()
        assertEquals(blockAtRest, firstBlock())

        // Tab: from the title to "+ Add type" (no tab typed into the title); Tab again to "+ Add property".
        onNodeWithTag(PAGE_TITLE_TAG).performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertIsFocused()
        assertEquals("The Hobbit", runOnIdle { fixture.editor.titleField.text.toString() })
        // Focus inside keeps them shown although the title lost it.
        onNodeWithTag(PropertiesTestTags.EMPTY_ADD_PROPERTY).assertIsEnabled()
        onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.EMPTY_ADD_PROPERTY).assertIsFocused()
        // Enter on it opens the add row (in the gap's place: the user asked for it).
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_NAME).assertExists()
    }

    @Test
    fun onTouchTheChipsShowWhileTheTitleIsFocusedAndTheHiddenGapIgnoresTaps() = withPage(PropertiesFixture.Content.Bare) { fixture ->
        show(fixture)
        val blockAtRest = firstBlock()
        // A tap on the hidden gap does nothing.
        onNodeWithTag(PropertiesTestTags.EMPTY_ADD_PROPERTY).performTouchInput { click(center) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_NAME).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertIsNotEnabled()
        // A tap on the title focuses it: the chips show, in place, and a tap on one works.
        onNodeWithTag(PAGE_TITLE_TAG).performTouchInput { click(center) }
        waitForIdle()
        onNodeWithTag(PAGE_TITLE_TAG).assertIsFocused()
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertIsEnabled()
        assertEquals(blockAtRest, firstBlock())
        onNodeWithTag(PropertiesTestTags.EMPTY_ADD_PROPERTY).performTouchInput { click(center) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_NAME).assertExists()
    }

    @Test
    fun shiftTabFromTheChipsGoesBackToTheTitle() = withPage(PropertiesFixture.Content.Bare) { fixture ->
        show(fixture)
        runOnIdle { fixture.editor.focusTarget!!.focusTitle() }
        waitForIdle()
        onNodeWithTag(PAGE_TITLE_TAG).performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertIsFocused()
        onNode(isFocused()).performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        waitForIdle()
        onNodeWithTag(PAGE_TITLE_TAG).assertIsFocused()
    }

    @Test
    fun aLongWrappingTitleKeepsTheChipsBelowItOnAPhone() = withPage(PropertiesFixture.Content.Bare) { fixture ->
        show(fixture, width = 360.dp)
        runOnIdle {
            fixture.editor.titleField.setTextAndPlaceCursorAtEnd("There and Back Again, a Hobbit's Holiday by Bilbo Baggins")
            fixture.editor.focusTarget!!.focusTitle()
        }
        waitForIdle()
        assertTrue(title().bottom - title().top >= 120.dp, "the title wraps onto several lines")
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertIsEnabled()
        assertEquals(PropertiesMetrics.TitleBottom + PropertiesMetrics.EmptyHeaderGap + BlockPadding, firstLineTop() - title().bottom)
        assertChipsClearTheText()
        // Still one line: the row scrolls sideways rather than wrapping.
        assertEquals(bounds(PropertiesTestTags.ADD_TYPE).top, bounds(PropertiesTestTags.ADD_TAGS).top)
    }

    @Test
    fun aPageWithTypesAndTagsKeepsTheApprovedLayout() = withPage(PropertiesFixture.Content.Full) { fixture ->
        show(fixture)
        onNodeWithTag(PropertiesTestTags.EMPTY_ACTIONS).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.CHIPS_AND_CONTAINER).assertExists()
        // Tags line 2 dp under the title, chips 5 dp under it, 24 dp from the container to the first line.
        val tags = bounds(PropertiesTestTags.TAGS_LINE)
        assertEquals(PropertiesMetrics.TitleBottom, tags.top - title().bottom)
        val chip = bounds(PropertiesTestTags.typeChip("Book"))
        assertEquals(PropertiesMetrics.TagsRowHeight + PropertiesMetrics.TagsToChips, chip.top - (title().bottom + PropertiesMetrics.TitleBottom))
        // The chips and container end with the editor's 21 dp, where the first block (3 dp padding) begins.
        val container = onNodeWithTag(PropertiesTestTags.CHIPS_AND_CONTAINER).getBoundsInRoot()
        assertEquals(container.bottom + BlockPadding, firstLineTop())
        onNodeWithTag(PropertiesTestTags.PROPERTIES_LINE).assertExists()
    }

    private companion object {
        const val FIRST_BLOCK = "In a hole in the ground there lived a hobbit."
        /** Paragraph blocks' vertical padding (PageEditor.blockPadding). */
        val BlockPadding = 3.dp
    }
}
