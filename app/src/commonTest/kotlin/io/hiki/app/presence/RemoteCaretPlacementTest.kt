package io.hiki.app.presence

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Where carets, flags and dots go (ui-rtc-carets.md "Common rules"; the mockup's drawFrame / layoutOverlaps), at
 * density 1 (px = dp) and 2.
 */
class RemoteCaretPlacementTest {
    private val pane = CaretPane(top = 0f, start = 0f, end = 600f)

    private fun input(key: String, arrival: Int, x: Float, top: Float = 100f, mark: CaretMark = CaretMark.Flag(40f)) =
        CaretInput(key, arrival, CaretBox(x, top, 24f), mark)

    @Test
    fun aFlagSitsOnTopOfItsCaretJoinedAtTheBottomStart() {
        val placed = RemoteCaretPlacement.place(listOf(input("anna", 0, 200f)), pane, 1f).single()
        val flag = placed.flag!!
        assertEquals(199f, flag.left, "start edge on the caret's start edge (x − 1)")
        assertEquals(84f, flag.top, "bottom edge at the caret's top (16 dp above)")
        assertEquals(16f, flag.height)
        assertEquals(PlacedFlag.Corner.BottomStart, flag.joinedCorner)
        assertEquals(199f, placed.barLeft(1f))
        val hit = placed.hitArea(1f)
        assertEquals(listOf(192f, 84f, 208f, 124f), hit.toList(), "16 dp wide, from the flag's top to the caret's bottom")
        val halo = placed.haloArea(1f)
        assertEquals(listOf(195f, 98f, 205f, 126f), halo.toList(), "10 dp wide, line + 4 dp")
    }

    @Test
    fun flagsFlipBelowNearTheTopAndTowardsTheStartNearTheEnd() {
        val atTop = RemoteCaretPlacement.place(listOf(input("top", 0, 100f, top = 10f)), pane, 1f).single().flag!!
        assertTrue(atTop.below)
        assertEquals(34f, atTop.top, "under the caret")
        assertEquals(PlacedFlag.Corner.TopStart, atTop.joinedCorner)
        // 16 dp above would end exactly 2 dp below the top: still above.
        val justFits = RemoteCaretPlacement.place(listOf(input("fits", 0, 100f, top = 18f)), pane, 1f).single().flag!!
        assertTrue(!justFits.below)

        val atEnd = RemoteCaretPlacement.place(listOf(input("end", 0, 570f)), pane, 1f).single().flag!!
        assertTrue(atEnd.towardsStart)
        assertEquals(571f, atEnd.right, "its end edge on the caret's end edge")
        assertEquals(PlacedFlag.Corner.BottomEnd, atEnd.joinedCorner)
        val both = RemoteCaretPlacement.place(listOf(input("corner", 0, 570f, top = 0f)), pane, 1f).single().flag!!
        assertEquals(PlacedFlag.Corner.TopEnd, both.joinedCorner)
    }

    @Test
    fun sameSpotCaretsSitSideBySideInArrivalOrderAndFlagsNeverOverlap() {
        val placed = RemoteCaretPlacement.place(listOf(input("tomas", 1, 300f), input("sam", 0, 300.5f)), pane, 1f).associateBy { it.key }
        assertEquals(300.5f, placed.getValue("sam").x, "the first to arrive keeps its place")
        assertEquals(302f, placed.getValue("tomas").x, "the later one 2 dp towards the end: one 4 dp two-tone bar")
        val sam = placed.getValue("sam").flag!!
        val tomas = placed.getValue("tomas").flag!!
        assertTrue(!sam.detached)
        assertEquals(sam.right + 2f, tomas.left, "moved to the end of the other + 2 dp")
        assertTrue(tomas.detached)
        assertEquals(null, tomas.joinedCorner, "all four corners rounded once detached")
    }

    @Test
    fun dotsArePinHeadsAndAvoidFlagsOnTheirLine() {
        val placed = RemoteCaretPlacement.place(
            listOf(input("anna", 0, 100f, mark = CaretMark.Dot), input("ben", 1, 102f, mark = CaretMark.Dot), input("carl", 2, 400f, top = 200f, mark = CaretMark.Dot)),
            pane, 1f,
        ).associateBy { it.key }
        val anna = placed.getValue("anna").dot!!
        assertEquals(97f, anna.left, "6 dp centred on the caret")
        assertEquals(96f, anna.top, "overlapping the caret's top by 2 dp")
        val ben = placed.getValue("ben").dot!!
        assertEquals(anna.left + anna.size + 2f, ben.left)
        assertEquals(397f, placed.getValue("carl").dot!!.left, "another line is left alone")
    }

    @Test
    fun densityScalesEveryMeasurement() {
        val placed = RemoteCaretPlacement.place(listOf(CaretInput("anna", 0, CaretBox(400f, 200f, 48f), CaretMark.Flag(80f))), CaretPane(0f, 0f, 1200f), 2f).single()
        assertEquals(398f, placed.flag!!.left)
        assertEquals(168f, placed.flag!!.top)
        assertEquals(32f, placed.flag!!.height)
        assertEquals(398f, placed.barLeft(2f))
    }
}
