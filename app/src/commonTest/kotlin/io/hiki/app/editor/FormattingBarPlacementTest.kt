package io.hiki.app.editor

import io.hiki.app.editor.FormattingBarPlacement.Placed
import io.hiki.app.editor.FormattingBarPlacement.Target
import kotlin.test.Test
import kotlin.test.assertEquals

class FormattingBarPlacementTest {
    private val barWidth = 300
    private val containerWidth = 1000
    private val margin = 16
    private val threshold = 48

    private fun resolve(previous: Placed?, target: Target, width: Int = containerWidth): Float =
        FormattingBarPlacement.resolveX(previous, target, barWidth, width, margin, threshold)

    private fun selection(left: Float, right: Float, line: Any = "line0") = Target(line, (left + right) / 2)

    @Test
    fun aBarClampedAtTheEdgeStaysWhileTheSelectionGrows() {
        // Centre 166 (clamped) over a selection at 0..40; the selection grows to 0..60.
        assertEquals(166f, resolve(Placed(166f, "line0"), selection(0f, 60f)))
    }

    @Test
    fun aNewSelectionIsCentredAndKeptOnScreen() {
        assertEquals(500f, resolve(null, selection(450f, 550f)))
        // Near the left edge: the bar stays 16 px in (its centre at 16 + 150).
        assertEquals(166f, resolve(null, selection(0f, 40f)))
        assertEquals(834f, resolve(null, selection(960f, 1000f)))
    }

    @Test
    fun applyingAFormatDoesNotMoveTheBar() {
        val placed = Placed(500f, "line0")
        // "**" added on both sides: the selection shifts right a little.
        assertEquals(500f, resolve(placed, selection(466f, 566f)))
        // Exactly the threshold away still keeps it.
        assertEquals(500f, resolve(placed, selection(498f, 598f)))
    }

    @Test
    fun aLargeShiftMovesTheBar() {
        val placed = Placed(500f, "line0")
        assertEquals(549f, resolve(placed, selection(499f, 599f)))
        assertEquals(300f, resolve(placed, selection(250f, 350f)))
    }

    @Test
    fun anotherFirstLineMovesTheBar() {
        assertEquals(510f, resolve(Placed(500f, "line0"), selection(460f, 560f, line = "line1")))
    }

    @Test
    fun aBarThatWouldGoOffScreenMoves() {
        // The window got narrower: at 450 the bar would end at 600, past 600 - 16, though only 16 px from its new place.
        assertEquals(434f, resolve(Placed(450f, "line0"), selection(440f, 500f), width = 600))
    }
}
