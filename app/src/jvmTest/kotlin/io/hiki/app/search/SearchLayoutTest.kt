package io.hiki.app.search

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.input.key.Key
import kotlin.test.assertEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import io.hiki.app.sidebar.InputKind
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.core.search.FilterKind
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The measurements of hiki/docs/ui-search.md in a real layout (headless desktop, in dp): the bar's equal 12 dp insets,
 * chip metrics, the 2 dp gap, row insets and heights, and the position and width rules for wide and narrow windows.
 */
@OptIn(ExperimentalTestApi::class)
class SearchLayoutTest {
    private val tree = listOf(
        SidebarNode(
            PageId("projects"), "Projects", iconKey = null,
            children = listOf(SidebarNode(PageId("sync"), "Operations and sync", iconKey = null), SidebarNode(PageId("trek"), "Trek planner", iconKey = null)),
        ),
    )
    // Titles are matched over the tree; the store answers content (asked only in scopes with content).
    private val source = PageSearchSource { request ->
        SearchHits(
            filteredPages = null,
            contentHits = if (request.contentTerms.isNotEmpty()) listOf(ContentHit(PageId("trek"), "Route, huts and the packing list. Sync offline maps before leaving.")) else emptyList(),
        )
    }

    private fun ComposeUiTest.showSearch(width: Dp, height: Dp, query: String = "sync") {
        val state = SearchState()
        state.query.edit { append(query) }
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.size(width, height)) {
                    SearchOverlay(state, source, tree, recentPageIds = emptyList(), inputKind = InputKind.Pointer, onOpenPage = {}, onDismiss = {})
                }
                LaunchedEffect(Unit) { state.open() }
            }
        }
        // Past the entry animation.
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
    }

    private fun SemanticsNodeInteraction.bounds(): DpRect = getUnclippedBoundsInRoot()

    private fun assertDp(expected: Dp, actual: Dp, what: String) {
        assertTrue(kotlin.math.abs(expected.value - actual.value) < 0.01f, "$what: expected $expected, was $actual")
    }

    @Test
    fun wideWindowMetrics() = runDesktopComposeUiTest(width = 1280, height = 800) {
        showSearch(1280.dp, 800.dp)
        val bar = onNodeWithTag(SearchTestTags.BAR).bounds()
        val results = onNodeWithTag(SearchTestTags.RESULTS).bounds()
        val leading = onNode(hasContentDescription("Clear search")).bounds()
        val all = onNode(hasText("All") and isSelectable()).bounds()
        val title = onNode(hasText("Title") and isSelectable()).bounds()
        val content = onNode(hasText("Content") and isSelectable()).bounds()
        val tabCap = onNode(hasText("Tab")).bounds()
        val titleRow = onNode(hasText("Operations and sync", substring = true)).bounds()
        val contentRow = onNode(hasText("Trek planner", substring = true)).bounds()
        println("SearchLayoutTest wide: bar=$bar results=$results leading=$leading all=$all title=$title content=$content tab=$tabCap titleRow=$titleRow contentRow=$contentRow")

        assertDp(300.dp, bar.left, "bar left (centred)")
        assertDp(680.dp, bar.right - bar.left, "bar width")
        assertDp(72.dp, bar.top, "bar top")
        assertDp(56.dp, bar.bottom - bar.top, "bar height")
        // 12 dp at both ends: the leading icon (centred in its 40 dp button) and the last chip.
        assertDp(12.dp, leading.left + 8.dp - bar.left, "leading icon inset")
        // The last chip is "Types" (the fourth scope, hiki/docs/ui-types.md "Search").
        val types = onNode(hasText("Types") and isSelectable()).bounds()
        assertDp(12.dp, bar.right - types.right, "last chip inset")
        assertDp(12.dp, content.top - bar.top, "chip top inset")
        listOf(all, title, content, types).forEach { chip -> assertDp(32.dp, chip.bottom - chip.top, "chip height") }
        assertDp(4.dp, title.left - all.right, "chip gap")
        assertDp(4.dp, content.left - title.right, "chip gap")
        assertDp(4.dp, types.left - content.right, "chip gap")
        // The cap's text node excludes its 2 × 6 dp padding: 8 dp to the chips, 20 dp high, centred.
        assertDp(8.dp, all.left - (tabCap.right + 6.dp), "Tab cap to chips")
        assertDp(20.dp, tabCap.bottom - tabCap.top + 4.dp, "Tab cap height")
        assertDp(18.dp, tabCap.top - 2.dp - bar.top, "Tab cap centred")
        // The 2 dp gap; same width as the bar.
        assertDp(2.dp, results.top - bar.bottom, "gap")
        assertDp(bar.left, results.left, "results left")
        assertDp(bar.right, results.right, "results right")
        // Rows: 4 dp from the surface on the left and on the right; 56 dp (title) and 60 dp (title + snippet).
        assertDp(4.dp, titleRow.left - results.left, "row left inset")
        assertDp(4.dp, results.right - titleRow.right, "row right inset")
        assertDp(56.dp, titleRow.bottom - titleRow.top, "title row height")
        assertDp(60.dp, contentRow.bottom - contentRow.top, "content row height")
        // Header "In content" (12 + 20 + 6) between the rows: 38 dp.
        assertDp(38.dp, contentRow.top - titleRow.bottom, "section header height")
        assertDp(4.dp, results.bottom - contentRow.bottom, "bottom padding")
    }

    @Test
    fun narrowWindowsMoveUpAndKeepSixteenDpSides() = runDesktopComposeUiTest(width = 700, height = 700) {
        showSearch(700.dp, 700.dp)
        val bar = onNodeWithTag(SearchTestTags.BAR).bounds()
        println("SearchLayoutTest narrow: bar=$bar")
        assertDp(12.dp, bar.top, "narrow top")
        assertDp(16.dp, bar.left, "narrow left margin")
        assertDp(668.dp, bar.right - bar.left, "narrow width")
    }

    @Test
    fun chipPaddingSelectedAndUnselected() = runDesktopComposeUiTest(width = 1280, height = 800) {
        showSearch(1280.dp, 800.dp, query = "")
        val all = onNode(hasText("All") and isSelectable()).bounds()
        val allLabel = onNode(hasText("All"), useUnmergedTree = true).bounds()
        val title = onNode(hasText("Title") and isSelectable()).bounds()
        val titleLabel = onNode(hasText("Title"), useUnmergedTree = true).bounds()
        println("SearchLayoutTest chips: All=$all label=$allLabel Title=$title label=$titleLabel")
        // Selected: 8 dp, the 18 dp check, 4 dp, the label, 12 dp.
        assertDp(30.dp, allLabel.left - all.left, "selected chip start (8 + 18 + 4)")
        assertDp(12.dp, all.right - allLabel.right, "selected chip end")
        // Unselected: 12 dp on both sides.
        assertDp(12.dp, titleLabel.left - title.left, "unselected chip start")
        assertDp(12.dp, title.right - titleLabel.right, "unselected chip end")
    }

    @Test
    fun filterChipMeasurements() = runDesktopComposeUiTest(width = 1280, height = 800) {
        // hiki/docs/ui-search-filters.md: 32 dp high; 8 dp, 18 dp icon, 4 dp, label, 8 dp, 18 dp close, 8 dp; 8 dp to the text.
        val state = SearchState()
        state.query.edit {
            append("#hiki")
            selection = androidx.compose.ui.text.TextRange(5)
        }
        state.commitSuggestion(FilterSuggestion(FilterKind.Tag, "hiki", 3))
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.size(1280.dp, 800.dp)) {
                    SearchOverlay(state, source, tree, recentPageIds = emptyList(), inputKind = InputKind.Pointer, onOpenPage = {}, onDismiss = {})
                }
                LaunchedEffect(Unit) { state.open() }
            }
        }
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        val chip = onNodeWithTag(SearchTestTags.FILTER_CHIP).bounds()
        val label = onNode(hasText("hiki"), useUnmergedTree = true).bounds()
        val close = onNodeWithTag(SearchTestTags.FILTER_CHIP_REMOVE, useUnmergedTree = true).bounds()
        val field = onNodeWithTag(SearchTestTags.FIELD).bounds()
        val bar = onNodeWithTag(SearchTestTags.BAR).bounds()
        assertDp(32.dp, chip.bottom - chip.top, "chip height")
        assertDp(30.dp, label.left - chip.left, "chip start (8 + 18 + 4)")
        assertDp(8.dp, close.left - label.right, "label to close")
        assertDp(18.dp, close.right - close.left, "close width")
        assertDp(8.dp, chip.right - close.right, "close to chip end")
        assertDp(8.dp, field.left - chip.right, "chip to text")
        // Centred in the bar.
        assertDp((bar.top + bar.bottom) / 2, (chip.top + chip.bottom) / 2, "chip centred vertically")
    }

    @Test
    fun keyboardSelectionScrollsIntoViewAndWraps() = runDesktopComposeUiTest(width = 1280, height = 560) {
        val manyPages = (1..12).map { SidebarNode(PageId("page$it"), "Page $it", iconKey = null) }
        val state = SearchState()
        state.query.edit { append("page") }
        setContent {
            HikiTheme(darkTheme = false) {
                SearchOverlay(state, TreeTitleSearchSource { manyPages }, manyPages, emptyList(), InputKind.Pointer, onOpenPage = {}, onDismiss = {})
                LaunchedEffect(Unit) { state.open() }
            }
        }
        mainClock.advanceTimeBy(2_000)
        waitForIdle()
        repeat(9) {
            onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.DirectionDown) }
            waitForIdle()
        }
        assertEquals(PageId("page10"), state.selectedPageId)
        val results = onNodeWithTag(SearchTestTags.RESULTS).bounds()
        val selectedNode = onNode(hasText("Page 10", substring = true) and isSelected())
        selectedNode.assertIsDisplayed()
        val selected = selectedNode.fetchSemanticsNode().boundsInRoot
        val resultsPx = onNodeWithTag(SearchTestTags.RESULTS).fetchSemanticsNode().boundsInRoot
        println("SearchLayoutTest scroll: results=$resultsPx selected=$selected")
        // Scrolled the least distance: the row sits at the bottom of the scroll area (4 dp above the surface's edge).
        assertTrue(selected.top >= resultsPx.top && kotlin.math.abs(resultsPx.bottom - 4f * density.density - selected.bottom) < 1f, "selected row not in view: $selected in $resultsPx")
        // Up from the first row wraps to the last.
        repeat(10) { onNodeWithTag(SearchTestTags.FIELD).performKeyInput { pressKey(Key.DirectionDown) } }
        waitForIdle()
        assertEquals(PageId("page8"), state.selectedPageId)
    }
}
