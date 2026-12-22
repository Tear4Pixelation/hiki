package io.hiki.app.editor.find

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The narrow-window rule (docs/ui-find-replace.md §2.2) at the widths the doc names. */
class FindBarLayoutTest {
    // Label Large widths of "Replace" and "All" in Inter, rounded (the bar measures the real ones).
    private val widths = FindBarLayout.widths(chevronLabel = 56.dp, replaceButtonLabel = 56.dp, replaceAllButtonLabel = 20.dp)

    private fun choose(contentWidth: Int) = FindBarLayout.choose(contentWidth.dp, widths)

    @Test
    fun theSegmentsHaveTheApprovedSizes() {
        assertEquals(384.dp, FindBarLayout.searchSegmentFixed + FindBarLayout.MinFieldWidth)
        assertEquals(188.dp, FindBarLayout.toolsSegment)
        assertEquals(100.dp, FindBarLayout.chevronSegment)
        assertEquals(676.dp, FindBarLayout.wideFixed + FindBarLayout.MinFieldWidth)
    }

    @Test
    fun aWideWindowGivesTheFieldItsFullWidth() {
        assertEquals(FindBarMode.Wide(barWidth = 876.dp, fieldWidth = 360.dp), choose(1280))
    }

    @Test
    fun theFieldShrinksFirstAndTheMarginsStay() {
        val mode = choose(800) as FindBarMode.Wide
        assertEquals(252.dp, mode.fieldWidth)
        assertEquals(768.dp, mode.barWidth)
        // Exactly the minimum: 676 + 2 × 16.
        assertEquals(FindBarMode.Wide(barWidth = 676.dp, fieldWidth = 160.dp), choose(708))
    }

    @Test
    fun belowTheWideMinimumTheBarIsCompact() {
        val at700 = choose(700)
        assertTrue(at700 is FindBarMode.Compact)
        assertEquals(668.dp, at700.barWidth)
        assertEquals(FindBarMode.Compact(barWidth = 568.dp, chevronLabel = true, replaceLabels = true), choose(600))
    }

    @Test
    fun phonesKeepTheLabelsWhileTheyFit() {
        assertEquals(FindBarMode.Compact(barWidth = 380.dp, chevronLabel = true, replaceLabels = true), choose(412))
        assertEquals(FindBarMode.Compact(barWidth = 328.dp, chevronLabel = true, replaceLabels = true), choose(360))
    }

    @Test
    fun veryNarrowWindowsDropTheLabelsInsteadOfOverflowing() {
        val mode = choose(320) as FindBarMode.Compact
        assertEquals(288.dp, mode.barWidth)
        assertEquals(false, mode.chevronLabel)
        assertEquals(false, mode.replaceLabels)
        // Icons only: the replace row keeps at least the minimum field.
        assertTrue(widths.compactReplaceFixedIcons + FindBarLayout.MinCompactFieldWidth <= mode.barWidth)
    }

    @Test
    fun aWiderToolsSegmentMovesTheSwitch() {
        val wider = widths.copy(wideFixed = widths.wideFixed + 44.dp)
        assertTrue(FindBarLayout.choose(708.dp, wider) is FindBarMode.Compact)
        assertTrue(FindBarLayout.choose(752.dp, wider) is FindBarMode.Wide)
    }
}
