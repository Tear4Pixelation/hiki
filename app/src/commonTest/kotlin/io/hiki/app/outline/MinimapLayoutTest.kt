package io.hiki.app.outline

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The minimap never outgrows the view: the pitch shrinks to 4 dp, then headings share dashes (docs/ui-outline.md §3). */
class MinimapLayoutTest {
    @Test
    fun dashesKeepTheirPitchWhileTheyFit() {
        val layout = minimapLayout(10, 600.dp)
        assertEquals(12.dp, layout.pitch)
        assertEquals((0 until 10).map { it..it }, layout.groups)
    }

    @Test
    fun thePitchShrinksDownToFourDp() {
        val layout = minimapLayout(100, 600.dp)
        assertEquals(6.dp, layout.pitch)
        assertEquals(100, layout.groups.size)
    }

    @Test
    fun beyondFourDpNeighboursShareADash() {
        val layout = minimapLayout(500, 600.dp)
        assertEquals(4.dp, layout.pitch)
        assertEquals(150, layout.groups.size)
        assertTrue(layout.pitch * layout.groups.size <= 600.dp)
        // Every heading is in exactly one dash, in order.
        assertEquals((0 until 500).toList(), layout.groups.flatMap { it.toList() })
        assertEquals(0, minimapLayout(0, 600.dp).groups.size)
        assertEquals(1, minimapLayout(50, 2.dp).groups.size)
    }
}
