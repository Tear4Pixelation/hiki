package io.hiki.app.ui.menu

import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Menus of the docked formatting bar stay above the on-screen keyboard (iPhone 393 x 852, keyboard 336). */
class MenuAboveKeyboardTest {
    private val window = IntSize(393, 852)
    private val keyboard = 336

    /** A bar button, 16 dp above the keyboard. */
    private val button = IntRect(left = 200, top = 456, right = 240, bottom = 496)

    @Test
    fun aMenuThatWouldGoUnderTheKeyboardOpensAboveItsButton() {
        val menu = IntSize(280, 300)
        val position = AboveKeyboardPositionProvider(BelowAnchorPositionProvider(), keyboard)
            .calculatePosition(button, window, LayoutDirection.Ltr, menu)
        assertEquals(button.top - menu.height, position.y)
        assertTrue(position.x + menu.width <= window.width)
    }

    @Test
    fun aTallMenuIsLimitedToTheRoomAboveItsButton() {
        assertEquals(392.dp, menuMaxHeightAboveKeyboard(852.dp, 336.dp, anchorTop = 456.dp))
        assertEquals(452.dp, menuMaxHeightAboveKeyboard(852.dp, 336.dp, anchorTop = null))
    }

    @Test
    fun aButtonNearTheTopUsesTheRoomBelowIt() {
        assertEquals(368.dp, menuMaxHeightAboveKeyboard(852.dp, 336.dp, anchorTop = 100.dp))
    }
}
