package io.hiki.app.ui.menu

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import kotlin.test.Test
import kotlin.test.assertEquals

class ContextMenuPositionTest {
    // The editor's area at (100, 50) in an 800 × 600 window; a 200 × 300 menu; 4 px between the menu and the line.
    private val anchor = IntRect(100, 50, 900, 650)
    private val window = IntSize(800, 600)
    private val menu = IntSize(200, 300)
    private val gap = 4

    private fun position(pointer: IntOffset, lineTop: Int, lineBottom: Int, direction: LayoutDirection = LayoutDirection.Ltr) =
        contextMenuPosition(anchor, window, direction, menu, pointer, lineTop, lineBottom, gap)

    @Test
    fun opensBelowTheLineStartingAtThePointer() {
        // Pointer in the middle of a line from 40 to 64: the menu's top is 4 px under the line, not at the pointer.
        assertEquals(IntOffset(150, 50 + 64 + 4), position(IntOffset(50, 52), lineTop = 40, lineBottom = 64))
    }

    @Test
    fun opensAboveTheLineWhenThereIsNoRoomBelow() {
        // Line from 400 to 424 (window 450..474): 300 px do not fit below, so the menu ends 4 px above the line.
        assertEquals(IntOffset(150, 50 + 400 - 4 - 300), position(IntOffset(50, 410), lineTop = 400, lineBottom = 424))
    }

    @Test
    fun neverCoversTheLineWhenEitherSideFits() {
        for (lineTop in 0..520 step 20) {
            val lineBottom = lineTop + 24
            val top = position(IntOffset(50, lineTop + 10), lineTop, lineBottom).y
            val lineInWindow = (anchor.top + lineTop)..(anchor.top + lineBottom)
            val fitsBelow = anchor.top + lineBottom + gap + menu.height <= window.height
            val fitsAbove = anchor.top + lineTop - gap - menu.height >= 0
            if (fitsBelow || fitsAbove) {
                val menuRange = top until top + menu.height
                assertEquals(false, lineInWindow.first in menuRange || lineInWindow.last in menuRange, "line at $lineTop")
            }
        }
    }

    @Test
    fun whenNeitherSideFitsItTakesTheRoomierSide() {
        val tall = IntSize(200, 560)
        // Line at 200..224 in the window (more room below): as low as the window allows.
        assertEquals(40, contextMenuPosition(anchor, window, LayoutDirection.Ltr, tall, IntOffset(0, 150), 150, 174, gap).y)
        // Line at 450..474 (more room above): at the window's top.
        assertEquals(0, contextMenuPosition(anchor, window, LayoutDirection.Ltr, tall, IntOffset(0, 400), 400, 424, gap).y)
    }

    @Test
    fun flipsLeftAtTheRightEdgeAndMirrorsForRightToLeft() {
        // Pointer at x 750 in the window: 200 px do not fit to the right, so the menu ends at the pointer.
        assertEquals(550, position(IntOffset(650, 10), 0, 20).x)
        assertEquals(50, position(IntOffset(150, 10), 0, 20, LayoutDirection.Rtl).x)
    }

    @Test
    fun aLineOfNoHeightWithoutGapIsAMenuAtThePointer() {
        val atPointer = AtPositionProvider(IntOffset(50, 52)).calculatePosition(anchor, window, LayoutDirection.Ltr, menu)
        assertEquals(IntOffset(150, 102), atPointer)
    }
}
